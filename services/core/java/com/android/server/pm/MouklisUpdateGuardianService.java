/*
 * Copyright (C) 2026 MouklisOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.server.pm;

import android.annotation.Nullable;
import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemProperties;
import android.os.UserHandle;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.ArrayMap;
import android.util.ArraySet;
import android.util.AtomicFile;
import android.util.Slog;
import android.util.Xml;

import com.android.server.LocalServices;
import com.android.server.SystemService;
import com.android.server.wm.ActivityInterceptorCallback;
import com.android.server.wm.ActivityTaskManagerInternal;

import org.json.JSONArray;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Locale;
import java.util.Properties;

/**
 * MouklisOS system_server resident package-update protection state engine.
 *
 * <p>The service is the trusted source of truth for direct package replacement, dependency protection, anonymous-installer protection, and V6
 * first-runtime stabilization protection. Android's normal activity-start interception chain blocks only foreground Activities;
 * services, receivers and background package work remain untouched. Dependency relationships are
 * loaded from a system XML policy instead of being hard-coded into the engine. A compact read-only
 * snapshot is mirrored through Settings.Global so the persistent Mouklis launcher can render
 * direct and dependency progress without exposing a new Binder service or SELinux surface.</p>
 */
public final class MouklisUpdateGuardianService extends SystemService {
    private static final String TAG = "MouklisUpdateGuardian";
    private static final int HISTORY_LIMIT = 200;
    private static final String FILE_PREFIX = "session_";
    private static final String FILE_SUFFIX = ".properties";

    private static final String LAUNCHER_PACKAGE = "com.moklas.moklisos";
    private static final String GUARD_ACTIVITY = "com.moklas.moklisos.UpdateGuardianActivity";
    private static final String DEPENDENCY_CONFIG =
            "/system/etc/mouklis/update_guardian_dependencies.xml";
    private static final String SETTINGS_ACTIVE_KEY = "mouklis_update_guardian_active";
    private static final String SETTINGS_LAST_EVENT_KEY = "mouklis_update_guardian_last_event";
    private static final String SETTINGS_HISTORY_KEY = "mouklis_update_guardian_history";
    private static final int UI_HISTORY_LIMIT = 50;
    private static final long UI_PUBLISH_DEBOUNCE_MS = 80L;
    private static final float MIN_PROGRESS_DELTA = 0.01f;
    private static final long STABILIZATION_POLL_MS = 2_000L;
    private static final int STABILIZATION_SESSION_BASE = -10_000;

    // Extras understood by the privileged Mouklis launcher guard card.
    private static final String EXTRA_PACKAGE_NAME = "mouklis.guardian.package";
    private static final String EXTRA_SESSION_ID = "mouklis.guardian.session_id";
    private static final String EXTRA_STATE = "mouklis.guardian.state";
    private static final String EXTRA_PROGRESS = "mouklis.guardian.progress";
    private static final String EXTRA_INSTALLER = "mouklis.guardian.installer";
    private static final String EXTRA_PROTECTION_TYPE = "mouklis.guardian.protection_type";
    private static final String EXTRA_PROVIDER_PACKAGE = "mouklis.guardian.provider_package";

    private final Object mLock = new Object();
    private final ArrayMap<Integer, UpdateRecord> mRecords = new ArrayMap<>();
    private final ArrayMap<String, Integer> mActivePackageToSession = new ArrayMap<>();
    private final ArrayMap<String, ArrayList<DependencyRule>> mDependencyRulesByProvider =
            new ArrayMap<>();
    private final ArrayMap<String, ArrayList<InstallerGuardRule>> mInstallerGuardRulesByInstaller =
            new ArrayMap<>();
    private final ArrayList<StabilizationRule> mStabilizationRules = new ArrayList<>();
    private final ArrayMap<String, StabilizationRuntime> mStabilizationByDependent =
            new ArrayMap<>();

    private final File mBaseDir;
    private final File mActiveDir;
    private final File mHistoryDir;
    private final HandlerThread mIoThread;
    private final Handler mIoHandler;

    private final LocalService mLocalService = new LocalService();
    private volatile boolean mUiBridgeReady;
    private boolean mInterceptorRegistered;

    private final Runnable mPublishActiveStateRunnable = this::publishActiveStateNow;
    private final Runnable mEvaluateStabilizationRunnable = this::evaluateStabilizationGuards;

    private final ActivityInterceptorCallback mActivityInterceptor =
            new ActivityInterceptorCallback() {
                @Override
                @Nullable
                public ActivityInterceptResult intercept(ActivityInterceptorInfo info) {
                    if (!mUiBridgeReady || info == null || info.aInfo == null) {
                        return null;
                    }

                    final String packageName = info.aInfo.packageName;
                    if (TextUtils.isEmpty(packageName) || LAUNCHER_PACKAGE.equals(packageName)) {
                        return null;
                    }

                    final MouklisUpdateGuardianInternal.Snapshot snapshot =
                            mLocalService.getLaunchProtection(packageName, info.userId);
                    if (snapshot == null || !snapshot.launchBlocked) {
                        return null;
                    }

                    mLocalService.noteBlockedUserLaunch(packageName, info.userId);

                    final Intent guardIntent = new Intent();
                    guardIntent.setClassName(LAUNCHER_PACKAGE, GUARD_ACTIVITY);
                    guardIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                            | Intent.FLAG_ACTIVITY_CLEAR_TOP
                            | Intent.FLAG_ACTIVITY_SINGLE_TOP
                            | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                            | Intent.FLAG_ACTIVITY_NO_HISTORY
                            | Intent.FLAG_ACTIVITY_NO_ANIMATION);
                    guardIntent.putExtra(EXTRA_PACKAGE_NAME, packageName);
                    guardIntent.putExtra(EXTRA_SESSION_ID, snapshot.sessionId);
                    guardIntent.putExtra(EXTRA_STATE, snapshot.state);
                    guardIntent.putExtra(EXTRA_PROGRESS, snapshot.progress);
                    guardIntent.putExtra(EXTRA_INSTALLER, snapshot.installerPackageName);
                    guardIntent.putExtra(EXTRA_PROTECTION_TYPE, snapshot.protectionType);
                    guardIntent.putExtra(EXTRA_PROVIDER_PACKAGE, snapshot.providerPackageName);

                    Slog.i(TAG, "Blocked foreground launch while package update is unsafe: "
                            + packageName + " state=" + snapshot.state
                            + " session=" + snapshot.sessionId);

                    // The bridge Activity is Theme.NoDisplay and immediately hands the request to
                    // a WindowManager system overlay. Do not force fullscreen/freeform here; doing
                    // so would create exactly the decorated desktop window the overlay is designed
                    // to avoid.
                    final ActivityOptions guardOptions = ActivityOptions.makeBasic();
                    return new ActivityInterceptResult(guardIntent, guardOptions);
                }
            };

    public MouklisUpdateGuardianService(Context context) {
        super(context);
        mBaseDir = new File(Environment.getDataSystemDirectory(), "mouklis_update_guardian");
        mActiveDir = new File(mBaseDir, "active");
        mHistoryDir = new File(mBaseDir, "history");
        mIoThread = new HandlerThread(TAG + ".io", Process.THREAD_PRIORITY_BACKGROUND);
        mIoThread.start();
        mIoHandler = new Handler(mIoThread.getLooper());
    }

    @Override
    public void onStart() {
        ensureDirectories();
        loadDependencyRules();
        LocalServices.addService(MouklisUpdateGuardianInternal.class, mLocalService);

        // A system_server restart necessarily interrupts any non-staged in-flight package update.
        // Recover stale records as terminal failures so a stale launch block can never survive.
        mIoHandler.post(this::recoverInterruptedRecords);
        Slog.i(TAG, "Mouklis Update Guardian V6 backend started");
    }

    @Override
    public void onBootPhase(int phase) {
        if (phase == SystemService.PHASE_ACTIVITY_MANAGER_READY) {
            mUiBridgeReady = true;
            final ActivityTaskManagerInternal atmInternal =
                    LocalServices.getService(ActivityTaskManagerInternal.class);
            if (atmInternal == null) {
                Slog.e(TAG, "ActivityTaskManagerInternal unavailable; launch interception disabled");
            } else if (!mInterceptorRegistered) {
                try {
                    atmInternal.registerActivityStartInterceptor(
                            ActivityInterceptorCallback.MOUKLIS_UPDATE_GUARDIAN_ORDERED_ID,
                            mActivityInterceptor);
                    mInterceptorRegistered = true;
                    Slog.i(TAG, "Activity launch interceptor registered");
                } catch (RuntimeException e) {
                    // Never destabilize system_server merely because optional Guardian interception
                    // could not be registered. The package update itself must continue normally.
                    Slog.e(TAG, "Unable to register activity launch interceptor", e);
                }
            }

            // Evaluate stabilization immediately. The installer persists gapps_state=installed
            // before its planned reboot, so protection can start before Play/Finsky has created
            // any PackageInstaller session.
            scheduleStabilizationEvaluation(0L);
            schedulePublishActiveState();
            mIoHandler.post(this::publishHistoryNow);
            return;
        }

        if (phase == SystemService.PHASE_BOOT_COMPLETED) {
            // Re-evaluate after the guarded GApps activation changes its state to active. This is
            // deliberately independent of PackageInstaller so the first-runtime gap stays closed.
            scheduleStabilizationEvaluation(500L);
        }
    }

    private final class LocalService extends MouklisUpdateGuardianInternal {
        @Override
        public void onSessionCreated(int sessionId, int userId, int installerUid,
                @Nullable String installerPackageName, @Nullable String packageHint,
                long createdMillis, @Nullable PackageIdentity oldIdentity) {
            final UpdateRecord copy;
            synchronized (mLock) {
                UpdateRecord record = mRecords.get(sessionId);
                if (record == null) {
                    record = new UpdateRecord(sessionId);
                    mRecords.put(sessionId, record);
                }
                record.userId = userId;
                record.installerUid = installerUid;
                record.installerPackageName = emptyToNull(installerPackageName);
                record.packageName = emptyToNull(packageHint);
                record.createdAt = createdMillis > 0 ? createdMillis : System.currentTimeMillis();
                record.state = STATE_SESSION_CREATED;
                record.safeToCancel = true;
                record.launchBlocked = false;
                record.result = "IN_PROGRESS";
                applyOldIdentity(record, oldIdentity);
                record.update = oldIdentity != null;
                record.lastChangedAt = System.currentTimeMillis();
                bindPackageLocked(record);
                copy = new UpdateRecord(record);
            }
            persistActiveAsync(copy);
            schedulePublishActiveState();
            logTransition(copy, "created");
        }

        @Override
        public void onSessionProgressChanged(int sessionId, float progress) {
            final UpdateRecord copy;
            synchronized (mLock) {
                final UpdateRecord record = mRecords.get(sessionId);
                if (record == null || record.isTerminal()) return;

                final float newProgress = constrainProgress(progress);
                final boolean stateChanged = STATE_SESSION_CREATED.equals(record.state);
                final boolean meaningfulProgress = newProgress >= 1f
                        || Math.abs(newProgress - record.progress) >= MIN_PROGRESS_DELTA;
                if (!stateChanged && !meaningfulProgress) {
                    return;
                }

                record.progress = newProgress;
                if (stateChanged) {
                    record.state = STATE_PREPARING;
                }
                record.lastChangedAt = System.currentTimeMillis();
                copy = new UpdateRecord(record);
            }
            persistActiveAsync(copy);
            schedulePublishActiveState();
        }

        @Override
        public void onSessionInstalling(int sessionId, @Nullable String packageName,
                long targetVersionCode, @Nullable PackageIdentity oldIdentity,
                long committedMillis) {
            final UpdateRecord copy;
            synchronized (mLock) {
                UpdateRecord record = mRecords.get(sessionId);
                if (record == null) {
                    record = new UpdateRecord(sessionId);
                    mRecords.put(sessionId, record);
                }
                if (packageName != null && !packageName.isEmpty()) {
                    if (record.packageName != null && !record.packageName.equals(packageName)) {
                        unbindPackageNameLocked(record.packageName, record.sessionId);
                    }
                    record.packageName = packageName;
                }
                record.targetVersionCode = targetVersionCode;
                record.installStartedAt = committedMillis > 0
                        ? committedMillis : System.currentTimeMillis();
                record.state = STATE_INSTALLING;
                // Once PackageInstaller has committed the session, cancellation is no longer
                // exposed as safe. The underlying install pipeline may already own staged files.
                record.safeToCancel = false;
                record.launchBlocked = false;
                record.lastChangedAt = System.currentTimeMillis();
                applyOldIdentity(record, oldIdentity);
                record.update = record.update || oldIdentity != null;
                bindPackageLocked(record);
                copy = new UpdateRecord(record);
            }
            persistActiveAsync(copy);
            schedulePublishActiveState();
            logTransition(copy, "installing");
        }

        @Override
        public void onPackageCommitStarted(String packageName, boolean replacing) {
            transitionPackage(packageName, STATE_COMMITTING, false,
                    replacing, true, "commit-started");
        }

        @Override
        public void onPackageReplacing(String packageName) {
            transitionPackage(packageName, STATE_REPLACING, false, true, true, "replacing");
        }

        @Override
        public void onPackageFinalizing(String packageName) {
            transitionPackage(packageName, STATE_FINALIZING, false, false, true, "finalizing");
        }

        @Override
        public void onSessionFinished(int sessionId, boolean success, int resultCode,
                @Nullable String resultMessage, @Nullable PackageIdentity finalIdentity) {
            final UpdateRecord copy;
            synchronized (mLock) {
                UpdateRecord record = mRecords.get(sessionId);
                if (record == null) {
                    record = new UpdateRecord(sessionId);
                    mRecords.put(sessionId, record);
                }
                applyNewIdentity(record, finalIdentity);
                record.resultCode = resultCode;
                record.resultMessage = emptyToNull(resultMessage);
                record.finishedAt = System.currentTimeMillis();
                record.safeToCancel = false;
                record.launchBlocked = false;
                record.progress = success ? 1f : record.progress;
                record.state = success ? STATE_READY : STATE_FAILED;
                if (success) {
                    record.result = "SUCCESS";
                } else if (resultCode == PackageManager.INSTALL_FAILED_ABORTED
                        && resultMessage != null
                        && resultMessage.toLowerCase().contains("abandon")) {
                    record.result = "CANCELLED";
                } else {
                    record.result = "FAILED";
                }
                record.lastChangedAt = record.finishedAt;
                unbindPackageLocked(record);
                copy = new UpdateRecord(record);
                mRecords.remove(sessionId);
            }
            finalizeRecordAsync(copy);
            publishTerminalEventAsync(copy);
            schedulePublishActiveState();
            logTransition(copy, success ? "ready" : "failed");
        }

        @Override
        @Nullable
        public Snapshot getActiveUpdate(String packageName, int userId) {
            synchronized (mLock) {
                final UpdateRecord record = findActiveRecordLocked(packageName, userId);
                return record != null ? record.toDirectSnapshot() : null;
            }
        }

        @Override
        @Nullable
        public Snapshot getLaunchProtection(String packageName, int userId) {
            synchronized (mLock) {
                final LaunchProtection protection =
                        findLaunchProtectionLocked(packageName, userId);
                return protection != null ? protection.toSnapshot() : null;
            }
        }

        @Override
        public boolean shouldBlockUserLaunch(String packageName, int userId) {
            synchronized (mLock) {
                final LaunchProtection protection =
                        findLaunchProtectionLocked(packageName, userId);
                return protection != null && protection.launchBlocked;
            }
        }

        @Override
        public void noteBlockedUserLaunch(String packageName, int userId) {
            UpdateRecord copy = null;
            boolean persistPackageSession = false;
            synchronized (mLock) {
                final LaunchProtection protection =
                        findLaunchProtectionLocked(packageName, userId);
                if (protection == null || !protection.launchBlocked) return;
                final UpdateRecord record = protection.providerRecord;
                record.blockedLaunchAttempts++;
                record.lastBlockedPackageName = packageName;
                if (!MouklisUpdateGuardianInternal.PROTECTION_STABILIZATION.equals(
                        protection.protectionType) && !packageName.equals(record.packageName)) {
                    record.dependencyBlockedLaunchAttempts++;
                }
                record.lastChangedAt = System.currentTimeMillis();
                copy = new UpdateRecord(record);
                persistPackageSession = !MouklisUpdateGuardianInternal.PROTECTION_STABILIZATION.equals(
                        protection.protectionType);
            }
            if (persistPackageSession && copy != null) {
                persistActiveAsync(copy);
            }
            schedulePublishActiveState();
        }

        @Override
        public void dump(PrintWriter pw) {
            dumpInternal(pw);
        }
    }

    private void transitionPackage(String packageName, String state, boolean safeToCancel,
            boolean forceUpdate, boolean blockIfUpdate, String reason) {
        if (packageName == null || packageName.isEmpty()) return;
        final UpdateRecord copy;
        synchronized (mLock) {
            final UpdateRecord record = findLatestActiveRecordLocked(packageName);
            if (record == null || record.isTerminal()) {
                Slog.w(TAG, "No active PackageInstaller session for " + packageName
                        + " at " + state);
                return;
            }
            final long now = System.currentTimeMillis();
            record.state = state;
            record.safeToCancel = safeToCancel;
            if (forceUpdate) {
                record.update = true;
            }
            record.launchBlocked = blockIfUpdate && record.update;
            if (MouklisUpdateGuardianInternal.STATE_COMMITTING.equals(state)
                    && record.commitStartedAt == 0) {
                record.commitStartedAt = now;
            } else if (MouklisUpdateGuardianInternal.STATE_REPLACING.equals(state)
                    && record.replaceStartedAt == 0) {
                record.replaceStartedAt = now;
            } else if (MouklisUpdateGuardianInternal.STATE_FINALIZING.equals(state)
                    && record.finalizingStartedAt == 0) {
                record.finalizingStartedAt = now;
            }
            record.lastChangedAt = now;
            copy = new UpdateRecord(record);
        }
        persistActiveAsync(copy);
        schedulePublishActiveState();
        logTransition(copy, reason);
    }

    @Nullable
    private UpdateRecord findActiveRecordLocked(String packageName, int userId) {
        final Integer sessionId = mActivePackageToSession.get(packageName);
        if (sessionId != null) {
            final UpdateRecord mapped = mRecords.get(sessionId);
            if (mapped != null && !mapped.isTerminal()
                    && mapped.userId == userId && packageName.equals(mapped.packageName)) {
                return mapped;
            }
        }

        UpdateRecord best = null;
        for (int i = 0; i < mRecords.size(); i++) {
            final UpdateRecord candidate = mRecords.valueAt(i);
            if (candidate.isTerminal() || candidate.userId != userId
                    || !packageName.equals(candidate.packageName)) {
                continue;
            }
            if (best == null || candidate.createdAt > best.createdAt) {
                best = candidate;
            }
        }
        return best;
    }

    @Nullable
    private UpdateRecord findLatestActiveRecordLocked(String packageName) {
        final Integer sessionId = mActivePackageToSession.get(packageName);
        if (sessionId != null) {
            final UpdateRecord mapped = mRecords.get(sessionId);
            if (mapped != null && !mapped.isTerminal()
                    && packageName.equals(mapped.packageName)) {
                return mapped;
            }
        }

        UpdateRecord best = null;
        for (int i = 0; i < mRecords.size(); i++) {
            final UpdateRecord candidate = mRecords.valueAt(i);
            if (candidate.isTerminal() || !packageName.equals(candidate.packageName)) continue;
            if (best == null || candidate.createdAt > best.createdAt) best = candidate;
        }
        return best;
    }

    @Nullable
    private LaunchProtection findLaunchProtectionLocked(String packageName, int userId) {
        final UpdateRecord direct = findActiveRecordLocked(packageName, userId);
        if (direct != null && direct.launchBlocked) {
            return LaunchProtection.direct(direct);
        }

        final LaunchProtection dependency = findDependencyProtectionLocked(packageName, userId);
        final LaunchProtection installerGuard = findInstallerGuardProtectionLocked(packageName, userId);

        if (dependency != null && installerGuard != null) {
            return isStrongerProtection(dependency, installerGuard) ? dependency : installerGuard;
        }
        if (dependency != null) return dependency;
        if (installerGuard != null) return installerGuard;

        final LaunchProtection stabilization =
                findStabilizationProtectionLocked(packageName, userId);
        if (stabilization != null) return stabilization;

        return direct != null ? LaunchProtection.direct(direct) : null;
    }

    @Nullable
    private LaunchProtection findDependencyProtectionLocked(String dependentPackage, int userId) {
        LaunchProtection best = null;
        for (int i = 0; i < mDependencyRulesByProvider.size(); i++) {
            final String providerPackage = mDependencyRulesByProvider.keyAt(i);
            final ArrayList<DependencyRule> rules = mDependencyRulesByProvider.valueAt(i);
            if (rules == null || rules.isEmpty()) continue;

            DependencyRule matchingRule = null;
            for (int j = 0; j < rules.size(); j++) {
                final DependencyRule rule = rules.get(j);
                if (dependentPackage.equals(rule.dependentPackage)) {
                    matchingRule = rule;
                    break;
                }
            }
            if (matchingRule == null) continue;

            final UpdateRecord provider = findActiveRecordLocked(providerPackage, userId);
            // A declared dependency is product policy, so it is valid for both replacement and
            // first-install sessions. Requiring oldIdentity/update=true here caused early Google
            // sessions with incomplete identity metadata to escape protection until commit.
            if (provider == null || !matchingRule.isProtectionActive(provider.state)) {
                continue;
            }

            final LaunchProtection candidate =
                    LaunchProtection.dependency(provider, dependentPackage, matchingRule);
            if (best == null || isStrongerProtection(candidate, best)) {
                best = candidate;
            }
        }
        return best;
    }


    @Nullable
    private LaunchProtection findInstallerGuardProtectionLocked(String dependentPackage, int userId) {
        LaunchProtection best = null;
        for (int i = 0; i < mRecords.size(); i++) {
            final UpdateRecord record = mRecords.valueAt(i);
            if (record == null || record.isTerminal() || record.userId != userId
                    || !TextUtils.isEmpty(record.packageName)
                    || TextUtils.isEmpty(record.installerPackageName)) {
                continue;
            }

            final ArrayList<InstallerGuardRule> rules =
                    mInstallerGuardRulesByInstaller.get(record.installerPackageName);
            if (rules == null || rules.isEmpty()) continue;

            for (int j = 0; j < rules.size(); j++) {
                final InstallerGuardRule rule = rules.get(j);
                if (!dependentPackage.equals(rule.dependentPackage)
                        || !rule.isProtectionActive(record.state)) {
                    continue;
                }
                final LaunchProtection candidate =
                        LaunchProtection.installerGuard(record, dependentPackage, rule);
                if (best == null || isStrongerProtection(candidate, best)) {
                    best = candidate;
                }
            }
        }
        return best;
    }

    private static boolean isStrongerProtection(LaunchProtection candidate,
            LaunchProtection current) {
        final int candidateRank = stateRank(candidate.providerRecord.state);
        final int currentRank = stateRank(current.providerRecord.state);
        if (candidateRank != currentRank) return candidateRank > currentRank;
        return candidate.providerRecord.lastChangedAt > current.providerRecord.lastChangedAt;
    }

    private static int stateRank(String state) {
        if (MouklisUpdateGuardianInternal.STATE_SESSION_CREATED.equals(state)) return 0;
        if (MouklisUpdateGuardianInternal.STATE_PREPARING.equals(state)) return 1;
        if (MouklisUpdateGuardianInternal.STATE_INSTALLING.equals(state)) return 2;
        if (MouklisUpdateGuardianInternal.STATE_COMMITTING.equals(state)) return 3;
        if (MouklisUpdateGuardianInternal.STATE_REPLACING.equals(state)) return 4;
        if (MouklisUpdateGuardianInternal.STATE_FINALIZING.equals(state)) return 5;
        return -1;
    }

    private void loadDependencyRules() {
        final File config = new File(DEPENDENCY_CONFIG);
        final ArrayMap<String, ArrayList<DependencyRule>> dependencies = new ArrayMap<>();
        final ArrayMap<String, ArrayList<InstallerGuardRule>> installerGuards = new ArrayMap<>();
        final ArrayList<StabilizationRule> stabilizations = new ArrayList<>();
        if (!config.isFile()) {
            Slog.i(TAG, "No protection policy found at " + config
                    + "; dependency, installer-guard and stabilization protection disabled");
            synchronized (mLock) {
                mDependencyRulesByProvider.clear();
                mInstallerGuardRulesByInstaller.clear();
                mStabilizationRules.clear();
                mStabilizationByDependent.clear();
            }
            return;
        }

        int dependencyCount = 0;
        int installerGuardCount = 0;
        int stabilizationCount = 0;
        try (FileInputStream in = new FileInputStream(config)) {
            final XmlPullParser parser = Xml.newPullParser();
            parser.setInput(in, "UTF-8");
            int event;
            while ((event = parser.next()) != XmlPullParser.END_DOCUMENT) {
                if (event != XmlPullParser.START_TAG) continue;

                final String tag = parser.getName();
                if ("dependency".equals(tag)) {
                    final String provider = emptyToNull(
                            parser.getAttributeValue(null, "provider"));
                    final String dependent = emptyToNull(
                            parser.getAttributeValue(null, "dependent"));
                    String blockFrom = normalizeBlockFrom(
                            parser.getAttributeValue(null, "blockFrom"),
                            MouklisUpdateGuardianInternal.STATE_PREPARING);

                    if (provider == null || dependent == null || provider.equals(dependent)) {
                        Slog.w(TAG, "Ignoring invalid dependency rule provider=" + provider
                                + " dependent=" + dependent);
                        continue;
                    }

                    final DependencyRule rule =
                            new DependencyRule(provider, dependent, blockFrom);
                    ArrayList<DependencyRule> rules = dependencies.get(provider);
                    if (rules == null) {
                        rules = new ArrayList<>();
                        dependencies.put(provider, rules);
                    }
                    boolean duplicate = false;
                    for (int i = 0; i < rules.size(); i++) {
                        if (rules.get(i).dependentPackage.equals(dependent)) {
                            duplicate = true;
                            break;
                        }
                    }
                    if (!duplicate) {
                        rules.add(rule);
                        dependencyCount++;
                    }
                } else if ("installer-guard".equals(tag)) {
                    final String installer = emptyToNull(
                            parser.getAttributeValue(null, "installer"));
                    final String dependent = emptyToNull(
                            parser.getAttributeValue(null, "dependent"));
                    String blockFrom = normalizeBlockFrom(
                            parser.getAttributeValue(null, "blockFrom"),
                            MouklisUpdateGuardianInternal.STATE_SESSION_CREATED);

                    if (installer == null || dependent == null) {
                        Slog.w(TAG, "Ignoring invalid installer-guard installer=" + installer
                                + " dependent=" + dependent);
                        continue;
                    }

                    final InstallerGuardRule rule =
                            new InstallerGuardRule(installer, dependent, blockFrom);
                    ArrayList<InstallerGuardRule> rules = installerGuards.get(installer);
                    if (rules == null) {
                        rules = new ArrayList<>();
                        installerGuards.put(installer, rules);
                    }
                    boolean duplicate = false;
                    for (int i = 0; i < rules.size(); i++) {
                        if (rules.get(i).dependentPackage.equals(dependent)) {
                            duplicate = true;
                            break;
                        }
                    }
                    if (!duplicate) {
                        rules.add(rule);
                        installerGuardCount++;
                    }
                } else if ("stabilization-guard".equals(tag)) {
                    final String dependent = emptyToNull(
                            parser.getAttributeValue(null, "dependent"));
                    final String requiredRaw = emptyToNull(
                            parser.getAttributeValue(null, "requiredPackages"));
                    final String activeProperty = emptyToNull(
                            parser.getAttributeValue(null, "activeProperty"));
                    final String activeValuesRaw = emptyToNull(
                            parser.getAttributeValue(null, "activeValues"));
                    final long quietMs = parseLongAttribute(
                            parser.getAttributeValue(null, "quietMs"), 30_000L, 5_000L);

                    final ArrayList<String> requiredPackages = splitCsv(requiredRaw);
                    final ArrayList<String> activeValues = splitCsv(activeValuesRaw);
                    if (dependent == null || requiredPackages.isEmpty()
                            || activeProperty == null || activeValues.isEmpty()) {
                        Slog.w(TAG, "Ignoring invalid stabilization-guard dependent=" + dependent
                                + " requiredPackages=" + requiredRaw
                                + " activeProperty=" + activeProperty);
                        continue;
                    }

                    boolean duplicate = false;
                    for (int i = 0; i < stabilizations.size(); i++) {
                        if (stabilizations.get(i).dependentPackage.equals(dependent)) {
                            duplicate = true;
                            break;
                        }
                    }
                    if (!duplicate) {
                        stabilizations.add(new StabilizationRule(
                                dependent, requiredPackages, activeProperty, activeValues, quietMs));
                        stabilizationCount++;
                    }
                }
            }
        } catch (Exception e) {
            Slog.e(TAG, "Unable to parse Update Guardian policy " + config, e);
            return;
        }

        synchronized (mLock) {
            mDependencyRulesByProvider.clear();
            for (int i = 0; i < dependencies.size(); i++) {
                mDependencyRulesByProvider.put(dependencies.keyAt(i), dependencies.valueAt(i));
            }
            mInstallerGuardRulesByInstaller.clear();
            for (int i = 0; i < installerGuards.size(); i++) {
                mInstallerGuardRulesByInstaller.put(
                        installerGuards.keyAt(i), installerGuards.valueAt(i));
            }
            mStabilizationRules.clear();
            mStabilizationRules.addAll(stabilizations);
            mStabilizationByDependent.clear();
            for (int i = 0; i < mStabilizationRules.size(); i++) {
                final StabilizationRule rule = mStabilizationRules.get(i);
                mStabilizationByDependent.put(rule.dependentPackage,
                        new StabilizationRuntime(rule, STABILIZATION_SESSION_BASE - i));
            }
        }
        Slog.i(TAG, "Loaded " + dependencyCount + " dependency rules, "
                + installerGuardCount + " installer-guard rules and "
                + stabilizationCount + " stabilization rules from " + config);
    }

    private static String normalizeBlockFrom(@Nullable String value, String fallback) {
        String state = emptyToNull(value);
        if (state == null) return fallback;
        state = state.trim().toUpperCase(Locale.ROOT);
        if (stateRank(state) < 0) {
            Slog.w(TAG, "Unknown blockFrom state " + state + "; using " + fallback);
            return fallback;
        }
        return state;
    }

    private static ArrayList<String> splitCsv(@Nullable String raw) {
        final ArrayList<String> values = new ArrayList<>();
        if (TextUtils.isEmpty(raw)) return values;
        final String[] parts = raw.split(",");
        for (String part : parts) {
            final String value = part != null ? part.trim() : "";
            if (!value.isEmpty() && !values.contains(value)) values.add(value);
        }
        return values;
    }

    private static long parseLongAttribute(@Nullable String value, long fallback, long minimum) {
        if (TextUtils.isEmpty(value)) return fallback;
        try {
            return Math.max(minimum, Long.parseLong(value.trim()));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private void scheduleStabilizationEvaluation(long delayMs) {
        mIoHandler.removeCallbacks(mEvaluateStabilizationRunnable);
        mIoHandler.postDelayed(mEvaluateStabilizationRunnable, Math.max(0L, delayMs));
    }

    private void evaluateStabilizationGuards() {
        final ArrayList<StabilizationRule> rules;
        synchronized (mLock) {
            rules = new ArrayList<>(mStabilizationRules);
        }
        if (rules.isEmpty()) return;

        final long now = System.currentTimeMillis();
        boolean anyActive = false;
        boolean publishChanged = false;

        for (int i = 0; i < rules.size(); i++) {
            final StabilizationRule rule = rules.get(i);
            final String propertyValue = SystemProperties.get(rule.activeProperty, "").trim();
            final boolean triggerActive = rule.activeValues.contains(propertyValue);

            int readyCount = 0;
            String firstPendingPackage = null;
            for (int j = 0; j < rule.requiredPackages.size(); j++) {
                final String requiredPackage = rule.requiredPackages.get(j);
                if (isPackageUpdatedIntoData(requiredPackage)) {
                    readyCount++;
                } else if (firstPendingPackage == null) {
                    firstPendingPackage = requiredPackage;
                }
            }
            final boolean allReady = readyCount == rule.requiredPackages.size();
            final File pendingMarker = stabilizationPendingMarker(rule);
            final boolean pendingPersisted = pendingMarker.isFile();
            boolean createPendingMarker = false;
            boolean clearPendingMarker = false;

            final boolean relevantSessionActive;
            StabilizationRuntime terminalRuntime = null;
            synchronized (mLock) {
                relevantSessionActive = hasRelevantActiveSessionLocked(rule);
                final StabilizationRuntime runtime =
                        mStabilizationByDependent.get(rule.dependentPackage);
                if (runtime == null) continue;

                final boolean wasActive = runtime.active;
                final long previousReadySince = runtime.readySince;
                final float previousProgress = runtime.record.progress;
                final String previousProvider = runtime.currentProviderPackage;

                if (!triggerActive) {
                    runtime.resetInactive();
                    clearPendingMarker = pendingPersisted;
                } else {
                    // Persisting the pending bit closes a subtle restart gap: if system_server or
                    // the whole device restarts after both packages reached /data/app but before
                    // the quiet window completed, protection resumes instead of assuming success.
                    if (!runtime.active && (!allReady || pendingPersisted)) {
                        runtime.activate(now);
                    }
                    if (runtime.active && !pendingPersisted) {
                        createPendingMarker = true;
                    }

                    if (runtime.active) {
                        runtime.currentProviderPackage = firstPendingPackage != null
                                ? firstPendingPackage : rule.dependentPackage;
                        runtime.record.packageName = runtime.currentProviderPackage;
                        runtime.record.state = MouklisUpdateGuardianInternal.STATE_STABILIZING;
                        runtime.record.result = "IN_PROGRESS";
                        runtime.record.resultMessage = "Waiting for first-runtime package stabilization";
                        runtime.record.progress = rule.requiredPackages.isEmpty() ? 0f
                                : ((float) readyCount / (float) rule.requiredPackages.size());
                        runtime.record.update = false;
                        runtime.record.safeToCancel = false;
                        runtime.record.launchBlocked = true;
                        runtime.record.lastChangedAt = now;

                        if (!allReady || relevantSessionActive) {
                            runtime.readySince = 0L;
                        } else if (runtime.readySince == 0L) {
                            runtime.readySince = now;
                        } else if (now - runtime.readySince >= rule.quietMs) {
                            runtime.active = false;
                            runtime.record.state = MouklisUpdateGuardianInternal.STATE_READY;
                            runtime.record.result = "STABILIZED";
                            runtime.record.resultMessage =
                                    "Required first-runtime package updates completed and remained quiet";
                            runtime.record.progress = 1f;
                            runtime.record.launchBlocked = false;
                            runtime.record.finishedAt = now;
                            runtime.record.lastChangedAt = now;
                            terminalRuntime = runtime.copyForTerminal();
                            clearPendingMarker = true;
                        }
                    }
                }

                if (wasActive != runtime.active
                        || previousReadySince != runtime.readySince
                        || Math.abs(previousProgress - runtime.record.progress) >= MIN_PROGRESS_DELTA
                        || !TextUtils.equals(previousProvider, runtime.currentProviderPackage)) {
                    publishChanged = true;
                }
                anyActive |= runtime.active;
            }

            if (createPendingMarker) {
                writeStabilizationPendingMarker(pendingMarker, rule, now);
            }
            if (clearPendingMarker && pendingMarker.exists() && !pendingMarker.delete()) {
                Slog.w(TAG, "Unable to clear stabilization marker " + pendingMarker);
            }

            if (terminalRuntime != null) {
                publishStabilizationTerminalEventAsync(terminalRuntime);
                Slog.i(TAG, "Stabilization completed for " + rule.dependentPackage
                        + " after required packages moved to /data/app and remained quiet for "
                        + rule.quietMs + "ms");
            }
        }

        if (publishChanged) {
            schedulePublishActiveState();
        }
        if (anyActive) {
            scheduleStabilizationEvaluation(STABILIZATION_POLL_MS);
        }
    }

    private File stabilizationPendingMarker(StabilizationRule rule) {
        final String safeName = rule.dependentPackage.replaceAll("[^A-Za-z0-9._-]", "_");
        return new File(mBaseDir, "stabilization_" + safeName + ".pending");
    }

    private void writeStabilizationPendingMarker(File marker, StabilizationRule rule, long now) {
        ensureDirectories();
        final AtomicFile atomicFile = new AtomicFile(marker, TAG);
        FileOutputStream out = null;
        try {
            out = atomicFile.startWrite();
            final Properties properties = new Properties();
            properties.setProperty("format", "1");
            properties.setProperty("dependent", rule.dependentPackage);
            properties.setProperty("startedAt", Long.toString(now));
            properties.store(out, "Mouklis Update Guardian stabilization pending");
            atomicFile.finishWrite(out);
        } catch (Exception e) {
            if (out != null) atomicFile.failWrite(out);
            Slog.e(TAG, "Unable to persist stabilization marker " + marker, e);
        }
    }

    private boolean isPackageUpdatedIntoData(String packageName) {
        if (TextUtils.isEmpty(packageName)) return false;
        try {
            final ApplicationInfo info = getContext().getPackageManager()
                    .getApplicationInfo(packageName, 0);
            return info.sourceDir != null && info.sourceDir.startsWith("/data/app/");
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            // During early boot PackageManager may not have finished exposing every package yet.
            // Fail closed: an unknown required package keeps stabilization protection active.
            return false;
        }
    }

    private boolean hasRelevantActiveSessionLocked(StabilizationRule rule) {
        for (int i = 0; i < mRecords.size(); i++) {
            final UpdateRecord record = mRecords.valueAt(i);
            if (record == null || record.isTerminal()) continue;
            if (!TextUtils.isEmpty(record.packageName)
                    && (rule.requiredPackages.contains(record.packageName)
                    || rule.dependentPackage.equals(record.packageName))) {
                return true;
            }
            // Preserve the guard while the dependent installer owns an anonymous child session.
            if (TextUtils.isEmpty(record.packageName)
                    && rule.dependentPackage.equals(record.installerPackageName)) {
                return true;
            }
        }
        return false;
    }

    @Nullable
    private LaunchProtection findStabilizationProtectionLocked(String packageName, int userId) {
        if (userId != UserHandle.USER_SYSTEM) return null;
        final StabilizationRuntime runtime = mStabilizationByDependent.get(packageName);
        if (runtime == null || !runtime.active || !runtime.record.launchBlocked) return null;
        return LaunchProtection.stabilization(
                runtime.record, runtime.rule.dependentPackage, runtime.currentProviderPackage);
    }

    private void publishStabilizationTerminalEventAsync(StabilizationRuntime runtime) {
        if (!mUiBridgeReady) return;
        final UpdateRecord copy = new UpdateRecord(runtime.record);
        final String targetPackage = runtime.rule.dependentPackage;
        final String providerPackage = runtime.currentProviderPackage;
        // The active-state publication that removes the synthetic guard is debounced by 80 ms.
        // Publish READY slightly later so Run-when-ready observes the cleared protection map and
        // does not accidentally re-arm itself against the just-completed stabilization record.
        mIoHandler.postDelayed(() -> {
            try {
                Settings.Global.putString(getContext().getContentResolver(),
                        SETTINGS_LAST_EVENT_KEY,
                        copy.toStabilizationUiJson(targetPackage, providerPackage).toString());
            } catch (RuntimeException e) {
                Slog.e(TAG, "Unable to publish stabilization terminal event", e);
            }
        }, 200L);
    }

    private void bindPackageLocked(UpdateRecord record) {
        if (record.packageName != null && !record.isTerminal()) {
            final Integer currentId = mActivePackageToSession.get(record.packageName);
            if (currentId == null) {
                mActivePackageToSession.put(record.packageName, record.sessionId);
            } else {
                final UpdateRecord current = mRecords.get(currentId);
                if (current == null || current.createdAt <= record.createdAt) {
                    mActivePackageToSession.put(record.packageName, record.sessionId);
                }
            }
        }
    }

    private void unbindPackageLocked(UpdateRecord record) {
        if (record.packageName == null) return;
        unbindPackageNameLocked(record.packageName, record.sessionId);
    }

    private void unbindPackageNameLocked(String packageName, int sessionId) {
        final Integer currentId = mActivePackageToSession.get(packageName);
        if (currentId != null && currentId == sessionId) {
            mActivePackageToSession.remove(packageName);
        }
    }

    private static void applyOldIdentity(UpdateRecord record, @Nullable MouklisUpdateGuardianInternal.PackageIdentity identity) {
        if (identity == null) return;
        record.oldVersionName = emptyToNull(identity.versionName);
        record.oldVersionCode = identity.versionCode;
        record.oldSourceDir = emptyToNull(identity.sourceDir);
        record.oldFirstInstallTime = identity.firstInstallTime;
        record.oldLastUpdateTime = identity.lastUpdateTime;
    }

    private static void applyNewIdentity(UpdateRecord record, @Nullable MouklisUpdateGuardianInternal.PackageIdentity identity) {
        if (identity == null) return;
        if (record.packageName == null) record.packageName = emptyToNull(identity.packageName);
        record.newVersionName = emptyToNull(identity.versionName);
        record.newVersionCode = identity.versionCode;
        record.newSourceDir = emptyToNull(identity.sourceDir);
        record.newFirstInstallTime = identity.firstInstallTime;
        record.newLastUpdateTime = identity.lastUpdateTime;
    }

    private void schedulePublishActiveState() {
        if (!mUiBridgeReady) return;
        mIoHandler.removeCallbacks(mPublishActiveStateRunnable);
        mIoHandler.postDelayed(mPublishActiveStateRunnable, UI_PUBLISH_DEBOUNCE_MS);
    }

    private void publishActiveStateNow() {
        if (!mUiBridgeReady) return;

        final JSONArray array = new JSONArray();
        synchronized (mLock) {
            final ArraySet<String> directBlockedKeys = new ArraySet<>();
            for (int i = 0; i < mRecords.size(); i++) {
                final UpdateRecord record = mRecords.valueAt(i);
                if (record.isTerminal() || TextUtils.isEmpty(record.packageName)) {
                    continue;
                }
                if (record.launchBlocked) {
                    directBlockedKeys.add(record.userId + ":" + record.packageName);
                }
                array.put(record.toUiJson());
            }

            // Project provider updates onto declared dependent apps. Keep these records synthetic:
            // history and PackageInstaller cancellation continue to refer only to the real provider
            // session, while launcher visuals get a trustworthy protected-app state.
            final ArrayMap<String, LaunchProtection> dependentProtections = new ArrayMap<>();
            for (int i = 0; i < mRecords.size(); i++) {
                final UpdateRecord provider = mRecords.valueAt(i);
                if (provider.isTerminal() || TextUtils.isEmpty(provider.packageName)) {
                    continue;
                }
                final ArrayList<DependencyRule> rules =
                        mDependencyRulesByProvider.get(provider.packageName);
                if (rules == null || rules.isEmpty()) continue;

                for (int j = 0; j < rules.size(); j++) {
                    final DependencyRule rule = rules.get(j);
                    if (!rule.isProtectionActive(provider.state)) continue;
                    final String key = provider.userId + ":" + rule.dependentPackage;
                    if (directBlockedKeys.contains(key)) continue;

                    final LaunchProtection candidate =
                            LaunchProtection.dependency(provider, rule.dependentPackage, rule);
                    final LaunchProtection current = dependentProtections.get(key);
                    if (current == null || isStrongerProtection(candidate, current)) {
                        dependentProtections.put(key, candidate);
                    }
                }
            }

            // Some installers, notably Google Play during background self/bootstrap updates, create
            // child sessions before they disclose the target package name. Those anonymous sessions
            // cannot be matched to a normal provider dependency yet. Product policy may therefore
            // conservatively protect the installer UI itself until PackageInstaller identifies the
            // child package; once packageName becomes known this synthetic guard disappears and the
            // normal direct/dependency rules take over.
            for (int i = 0; i < mRecords.size(); i++) {
                final UpdateRecord anonymous = mRecords.valueAt(i);
                if (anonymous.isTerminal() || !TextUtils.isEmpty(anonymous.packageName)
                        || TextUtils.isEmpty(anonymous.installerPackageName)) {
                    continue;
                }
                final ArrayList<InstallerGuardRule> rules =
                        mInstallerGuardRulesByInstaller.get(anonymous.installerPackageName);
                if (rules == null || rules.isEmpty()) continue;

                for (int j = 0; j < rules.size(); j++) {
                    final InstallerGuardRule rule = rules.get(j);
                    if (!rule.isProtectionActive(anonymous.state)) continue;
                    final String key = anonymous.userId + ":" + rule.dependentPackage;
                    if (directBlockedKeys.contains(key)) continue;

                    final LaunchProtection candidate = LaunchProtection.installerGuard(
                            anonymous, rule.dependentPackage, rule);
                    final LaunchProtection current = dependentProtections.get(key);
                    if (current == null || isStrongerProtection(candidate, current)) {
                        dependentProtections.put(key, candidate);
                    }
                }
            }

            // If no concrete PackageInstaller protection is currently stronger, expose the
            // first-runtime stabilization guard as a synthetic active protection. This is what
            // makes Diagnostics and desktop icons show protection even before Play/Finsky creates
            // its first package session.
            for (int i = 0; i < mStabilizationByDependent.size(); i++) {
                final StabilizationRuntime runtime = mStabilizationByDependent.valueAt(i);
                if (runtime == null || !runtime.active || !runtime.record.launchBlocked) continue;
                final String key = UserHandle.USER_SYSTEM + ":" + runtime.rule.dependentPackage;
                if (directBlockedKeys.contains(key) || dependentProtections.containsKey(key)) {
                    continue;
                }
                dependentProtections.put(key, LaunchProtection.stabilization(
                        runtime.record, runtime.rule.dependentPackage,
                        runtime.currentProviderPackage));
            }

            for (int i = 0; i < dependentProtections.size(); i++) {
                final LaunchProtection protection = dependentProtections.valueAt(i);
                if (!protection.launchBlocked) continue;
                if (MouklisUpdateGuardianInternal.PROTECTION_INSTALLER_GUARD.equals(
                        protection.protectionType)) {
                    array.put(protection.providerRecord.toInstallerGuardUiJson(
                            protection.targetPackage));
                } else if (MouklisUpdateGuardianInternal.PROTECTION_STABILIZATION.equals(
                        protection.protectionType)) {
                    array.put(protection.providerRecord.toStabilizationUiJson(
                            protection.targetPackage, protection.providerPackageName));
                } else {
                    array.put(protection.providerRecord.toDependencyUiJson(
                            protection.targetPackage));
                }
            }
        }

        try {
            Settings.Global.putString(getContext().getContentResolver(),
                    SETTINGS_ACTIVE_KEY, array.toString());
        } catch (RuntimeException e) {
            // UI publication is deliberately non-critical. Package installation must never fail
            // because the optional launcher presentation channel is unavailable.
            Slog.e(TAG, "Unable to publish active Guardian snapshot", e);
        }
    }

    private void publishTerminalEventAsync(UpdateRecord record) {
        if (!mUiBridgeReady) return;
        final UpdateRecord copy = new UpdateRecord(record);
        mIoHandler.post(() -> {
            try {
                Settings.Global.putString(getContext().getContentResolver(),
                        SETTINGS_LAST_EVENT_KEY, copy.toUiJson().toString());
            } catch (RuntimeException e) {
                Slog.e(TAG, "Unable to publish terminal Guardian event", e);
            }
        });
    }

    private void publishHistoryNow() {
        if (!mUiBridgeReady) return;

        final JSONArray array = new JSONArray();
        try {
            ensureDirectories();
            final File[] files = mHistoryDir.listFiles((dir, name) ->
                    name.startsWith("update_") && name.endsWith(FILE_SUFFIX));
            if (files != null && files.length > 0) {
                Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
                final int count = Math.min(files.length, UI_HISTORY_LIMIT);
                for (int i = 0; i < count; i++) {
                    final UpdateRecord record = readRecord(files[i]);
                    if (record == null || TextUtils.isEmpty(record.packageName)) {
                        continue;
                    }
                    array.put(record.toUiJson());
                }
            }
            Settings.Global.putString(getContext().getContentResolver(),
                    SETTINGS_HISTORY_KEY, array.toString());
        } catch (RuntimeException e) {
            Slog.e(TAG, "Unable to publish Guardian history snapshot", e);
        }
    }

    private void persistActiveAsync(UpdateRecord record) {
        mIoHandler.post(() -> writeRecord(new File(mActiveDir,
                FILE_PREFIX + record.sessionId + FILE_SUFFIX), record));
    }

    private void finalizeRecordAsync(UpdateRecord record) {
        mIoHandler.post(() -> {
            ensureDirectories();
            final long stamp = record.finishedAt > 0 ? record.finishedAt : System.currentTimeMillis();
            final File historyFile = new File(mHistoryDir,
                    "update_" + stamp + "_" + record.sessionId + FILE_SUFFIX);
            writeRecord(historyFile, record);
            final File active = new File(mActiveDir, FILE_PREFIX + record.sessionId + FILE_SUFFIX);
            if (active.exists() && !active.delete()) {
                Slog.w(TAG, "Unable to delete finalized active record " + active);
            }
            trimHistory();
            publishHistoryNow();
        });
    }

    private void recoverInterruptedRecords() {
        ensureDirectories();
        final File[] files = mActiveDir.listFiles((dir, name) ->
                name.startsWith(FILE_PREFIX) && name.endsWith(FILE_SUFFIX));
        if (files == null || files.length == 0) return;

        for (File file : files) {
            final UpdateRecord record = readRecord(file);
            if (record == null) {
                if (!file.delete()) Slog.w(TAG, "Unable to delete unreadable record " + file);
                continue;
            }
            if (!record.isTerminal()) {
                record.state = MouklisUpdateGuardianInternal.STATE_FAILED;
                record.result = "INTERRUPTED";
                record.resultMessage = "system_server restarted while package update was active";
                record.safeToCancel = false;
                record.launchBlocked = false;
                record.finishedAt = System.currentTimeMillis();
                record.lastChangedAt = record.finishedAt;
                writeRecord(new File(mHistoryDir,
                        "update_" + record.finishedAt + "_" + record.sessionId + FILE_SUFFIX),
                        record);
            }
            if (!file.delete()) Slog.w(TAG, "Unable to delete recovered active record " + file);
        }
        trimHistory();
        publishHistoryNow();
    }

    private void ensureDirectories() {
        if (!mBaseDir.exists() && !mBaseDir.mkdirs()) {
            Slog.w(TAG, "Unable to create " + mBaseDir);
        }
        if (!mActiveDir.exists() && !mActiveDir.mkdirs()) {
            Slog.w(TAG, "Unable to create " + mActiveDir);
        }
        if (!mHistoryDir.exists() && !mHistoryDir.mkdirs()) {
            Slog.w(TAG, "Unable to create " + mHistoryDir);
        }
    }

    private void writeRecord(File destination, UpdateRecord record) {
        ensureDirectories();
        final Properties properties = record.toProperties();
        final AtomicFile atomicFile = new AtomicFile(destination, TAG);
        FileOutputStream out = null;
        try {
            out = atomicFile.startWrite();
            properties.store(out, "Mouklis Update Guardian V6");
            atomicFile.finishWrite(out);
        } catch (Exception e) {
            if (out != null) atomicFile.failWrite(out);
            Slog.e(TAG, "Failed to persist " + destination, e);
        }
    }

    @Nullable
    private UpdateRecord readRecord(File source) {
        final Properties properties = new Properties();
        try (FileInputStream in = new FileInputStream(source)) {
            properties.load(in);
            return UpdateRecord.fromProperties(properties);
        } catch (Exception e) {
            Slog.e(TAG, "Failed to read " + source, e);
            return null;
        }
    }

    private void trimHistory() {
        final File[] files = mHistoryDir.listFiles((dir, name) -> name.endsWith(FILE_SUFFIX));
        if (files == null || files.length <= HISTORY_LIMIT) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        for (int i = HISTORY_LIMIT; i < files.length; i++) {
            if (!files[i].delete()) Slog.w(TAG, "Unable to trim history record " + files[i]);
        }
    }

    private void dumpInternal(PrintWriter pw) {
        pw.println("Mouklis Update Guardian V6");
        pw.println("Base directory: " + mBaseDir);
        pw.println("Dependency policy: " + DEPENDENCY_CONFIG);
        synchronized (mLock) {
            int dependencyCount = 0;
            for (int i = 0; i < mDependencyRulesByProvider.size(); i++) {
                final ArrayList<DependencyRule> rules = mDependencyRulesByProvider.valueAt(i);
                dependencyCount += rules != null ? rules.size() : 0;
            }
            int installerGuardCount = 0;
            for (int i = 0; i < mInstallerGuardRulesByInstaller.size(); i++) {
                final ArrayList<InstallerGuardRule> rules =
                        mInstallerGuardRulesByInstaller.valueAt(i);
                installerGuardCount += rules != null ? rules.size() : 0;
            }
            pw.println("Dependency rules: " + dependencyCount);
            pw.println("Installer-guard rules: " + installerGuardCount);
            pw.println("Stabilization rules: " + mStabilizationRules.size());
            for (int i = 0; i < mStabilizationByDependent.size(); i++) {
                final StabilizationRuntime runtime = mStabilizationByDependent.valueAt(i);
                if (runtime != null) {
                    pw.println("  stabilization " + runtime.rule.dependentPackage
                            + " active=" + runtime.active
                            + " progress=" + runtime.record.progress
                            + " provider=" + stringValue(runtime.currentProviderPackage)
                            + " readySince=" + runtime.readySince);
                }
            }
        }
        pw.println();
        pw.println("Active package operations:");
        synchronized (mLock) {
            if (mRecords.isEmpty()) {
                pw.println("  <none>");
            } else {
                for (int i = 0; i < mRecords.size(); i++) {
                    final UpdateRecord record = mRecords.valueAt(i);
                    if (!record.isTerminal()) {
                        pw.println("  " + record.toSummary());
                    }
                }
            }
        }

        pw.println();
        pw.println("Recent persisted operations:");
        final File[] files = mHistoryDir.listFiles((dir, name) -> name.endsWith(FILE_SUFFIX));
        if (files == null || files.length == 0) {
            pw.println("  <none>");
            return;
        }
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        final int count = Math.min(20, files.length);
        for (int i = 0; i < count; i++) {
            final UpdateRecord record = readRecord(files[i]);
            if (record != null) pw.println("  " + record.toSummary());
        }
    }

    private static float constrainProgress(float progress) {
        if (Float.isNaN(progress)) return 0f;
        return Math.max(0f, Math.min(1f, progress));
    }

    @Nullable
    private static String emptyToNull(@Nullable String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    private static String stringValue(@Nullable String value) {
        return value != null ? value : "";
    }

    private static long parseLong(Properties properties, String key, long fallback) {
        try {
            return Long.parseLong(properties.getProperty(key, Long.toString(fallback)));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static int parseInt(Properties properties, String key, int fallback) {
        try {
            return Integer.parseInt(properties.getProperty(key, Integer.toString(fallback)));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static float parseFloat(Properties properties, String key, float fallback) {
        try {
            return Float.parseFloat(properties.getProperty(key, Float.toString(fallback)));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static boolean parseBoolean(Properties properties, String key, boolean fallback) {
        final String value = properties.getProperty(key);
        return value != null ? Boolean.parseBoolean(value) : fallback;
    }

    private static void logTransition(UpdateRecord record, String reason) {
        Slog.i(TAG, "session=" + record.sessionId
                + " package=" + stringValue(record.packageName)
                + " state=" + record.state
                + " progress=" + record.progress
                + " update=" + record.update
                + " block=" + record.launchBlocked
                + " reason=" + reason);
    }

    private static final class DependencyRule {
        final String providerPackage;
        final String dependentPackage;
        final String blockFromState;

        DependencyRule(String providerPackage, String dependentPackage, String blockFromState) {
            this.providerPackage = providerPackage;
            this.dependentPackage = dependentPackage;
            this.blockFromState = blockFromState;
        }

        boolean isProtectionActive(String state) {
            final int currentRank = stateRank(state);
            final int startRank = stateRank(blockFromState);
            return currentRank >= 0 && startRank >= 0 && currentRank >= startRank;
        }
    }

    private static final class InstallerGuardRule {
        final String installerPackage;
        final String dependentPackage;
        final String blockFromState;

        InstallerGuardRule(String installerPackage, String dependentPackage,
                String blockFromState) {
            this.installerPackage = installerPackage;
            this.dependentPackage = dependentPackage;
            this.blockFromState = blockFromState;
        }

        boolean isProtectionActive(String state) {
            final int currentRank = stateRank(state);
            final int startRank = stateRank(blockFromState);
            return currentRank >= 0 && startRank >= 0 && currentRank >= startRank;
        }
    }

    private static final class StabilizationRule {
        final String dependentPackage;
        final ArrayList<String> requiredPackages;
        final String activeProperty;
        final ArrayList<String> activeValues;
        final long quietMs;

        StabilizationRule(String dependentPackage, ArrayList<String> requiredPackages,
                String activeProperty, ArrayList<String> activeValues, long quietMs) {
            this.dependentPackage = dependentPackage;
            this.requiredPackages = new ArrayList<>(requiredPackages);
            this.activeProperty = activeProperty;
            this.activeValues = new ArrayList<>(activeValues);
            this.quietMs = quietMs;
        }
    }

    private static final class StabilizationRuntime {
        final StabilizationRule rule;
        final UpdateRecord record;
        boolean active;
        long readySince;
        @Nullable String currentProviderPackage;

        StabilizationRuntime(StabilizationRule rule, int syntheticSessionId) {
            this(rule, new UpdateRecord(syntheticSessionId), false, 0L,
                    rule.dependentPackage);
            record.userId = UserHandle.USER_SYSTEM;
            record.installerUid = -1;
            record.installerPackageName = rule.dependentPackage;
            record.packageName = rule.dependentPackage;
            record.state = MouklisUpdateGuardianInternal.STATE_STABILIZING;
            record.result = "IN_PROGRESS";
            record.safeToCancel = false;
            record.launchBlocked = false;
        }

        private StabilizationRuntime(StabilizationRule rule, UpdateRecord record,
                boolean active, long readySince, @Nullable String currentProviderPackage) {
            this.rule = rule;
            this.record = record;
            this.active = active;
            this.readySince = readySince;
            this.currentProviderPackage = currentProviderPackage;
        }

        void activate(long now) {
            active = true;
            readySince = 0L;
            record.userId = UserHandle.USER_SYSTEM;
            record.installerUid = -1;
            record.installerPackageName = rule.dependentPackage;
            record.packageName = rule.dependentPackage;
            record.state = MouklisUpdateGuardianInternal.STATE_STABILIZING;
            record.result = "IN_PROGRESS";
            record.resultCode = 0;
            record.resultMessage = "Waiting for first-runtime package stabilization";
            record.progress = 0f;
            record.update = false;
            record.safeToCancel = false;
            record.launchBlocked = true;
            record.createdAt = now;
            record.installStartedAt = 0L;
            record.commitStartedAt = 0L;
            record.replaceStartedAt = 0L;
            record.finalizingStartedAt = 0L;
            record.finishedAt = 0L;
            record.lastChangedAt = now;
            currentProviderPackage = rule.dependentPackage;
        }

        void resetInactive() {
            active = false;
            readySince = 0L;
            record.launchBlocked = false;
        }

        StabilizationRuntime copyForTerminal() {
            return new StabilizationRuntime(rule, new UpdateRecord(record), active, readySince,
                    currentProviderPackage);
        }
    }

    private static final class LaunchProtection {
        final UpdateRecord providerRecord;
        final String targetPackage;
        final String protectionType;
        final boolean launchBlocked;
        @Nullable final String providerPackageName;

        private LaunchProtection(UpdateRecord providerRecord, String targetPackage,
                String protectionType, boolean launchBlocked,
                @Nullable String providerPackageName) {
            this.providerRecord = providerRecord;
            this.targetPackage = targetPackage;
            this.protectionType = protectionType;
            this.launchBlocked = launchBlocked;
            this.providerPackageName = providerPackageName;
        }

        static LaunchProtection direct(UpdateRecord record) {
            return new LaunchProtection(record, record.packageName,
                    MouklisUpdateGuardianInternal.PROTECTION_DIRECT, record.launchBlocked,
                    record.packageName);
        }

        static LaunchProtection dependency(UpdateRecord provider, String dependentPackage,
                DependencyRule rule) {
            return new LaunchProtection(provider, dependentPackage,
                    MouklisUpdateGuardianInternal.PROTECTION_DEPENDENCY,
                    rule.isProtectionActive(provider.state), provider.packageName);
        }

        static LaunchProtection installerGuard(UpdateRecord provider, String dependentPackage,
                InstallerGuardRule rule) {
            return new LaunchProtection(provider, dependentPackage,
                    MouklisUpdateGuardianInternal.PROTECTION_INSTALLER_GUARD,
                    rule.isProtectionActive(provider.state), provider.installerPackageName);
        }

        static LaunchProtection stabilization(UpdateRecord provider, String dependentPackage,
                @Nullable String providerPackageName) {
            return new LaunchProtection(provider, dependentPackage,
                    MouklisUpdateGuardianInternal.PROTECTION_STABILIZATION,
                    provider.launchBlocked, providerPackageName);
        }

        MouklisUpdateGuardianInternal.Snapshot toSnapshot() {
            if (MouklisUpdateGuardianInternal.PROTECTION_DIRECT.equals(protectionType)) {
                return providerRecord.toDirectSnapshot();
            }
            return new MouklisUpdateGuardianInternal.Snapshot(
                    providerRecord.sessionId,
                    providerRecord.userId,
                    targetPackage,
                    providerRecord.installerPackageName,
                    providerRecord.state,
                    providerRecord.progress,
                    false /* target itself is not the package being replaced */,
                    false /* cancellation belongs to the real PackageInstaller session */,
                    launchBlocked,
                    providerRecord.blockedLaunchAttempts,
                    protectionType,
                    providerPackageName);
        }
    }

    private static final class UpdateRecord {
        final int sessionId;
        int userId;
        int installerUid;
        @Nullable String installerPackageName;
        @Nullable String packageName;
        String state = MouklisUpdateGuardianInternal.STATE_SESSION_CREATED;
        String result = "IN_PROGRESS";
        @Nullable String resultMessage;
        int resultCode;
        float progress;
        boolean update;
        boolean safeToCancel = true;
        boolean launchBlocked;
        int blockedLaunchAttempts;
        int dependencyBlockedLaunchAttempts;
        @Nullable String lastBlockedPackageName;

        long createdAt;
        long installStartedAt;
        long commitStartedAt;
        long replaceStartedAt;
        long finalizingStartedAt;
        long finishedAt;
        long lastChangedAt;
        long targetVersionCode = -1L;

        @Nullable String oldVersionName;
        long oldVersionCode = -1L;
        @Nullable String oldSourceDir;
        long oldFirstInstallTime;
        long oldLastUpdateTime;

        @Nullable String newVersionName;
        long newVersionCode = -1L;
        @Nullable String newSourceDir;
        long newFirstInstallTime;
        long newLastUpdateTime;

        UpdateRecord(int sessionId) {
            this.sessionId = sessionId;
        }

        UpdateRecord(UpdateRecord other) {
            sessionId = other.sessionId;
            userId = other.userId;
            installerUid = other.installerUid;
            installerPackageName = other.installerPackageName;
            packageName = other.packageName;
            state = other.state;
            result = other.result;
            resultMessage = other.resultMessage;
            resultCode = other.resultCode;
            progress = other.progress;
            update = other.update;
            safeToCancel = other.safeToCancel;
            launchBlocked = other.launchBlocked;
            blockedLaunchAttempts = other.blockedLaunchAttempts;
            dependencyBlockedLaunchAttempts = other.dependencyBlockedLaunchAttempts;
            lastBlockedPackageName = other.lastBlockedPackageName;
            createdAt = other.createdAt;
            installStartedAt = other.installStartedAt;
            commitStartedAt = other.commitStartedAt;
            replaceStartedAt = other.replaceStartedAt;
            finalizingStartedAt = other.finalizingStartedAt;
            finishedAt = other.finishedAt;
            lastChangedAt = other.lastChangedAt;
            targetVersionCode = other.targetVersionCode;
            oldVersionName = other.oldVersionName;
            oldVersionCode = other.oldVersionCode;
            oldSourceDir = other.oldSourceDir;
            oldFirstInstallTime = other.oldFirstInstallTime;
            oldLastUpdateTime = other.oldLastUpdateTime;
            newVersionName = other.newVersionName;
            newVersionCode = other.newVersionCode;
            newSourceDir = other.newSourceDir;
            newFirstInstallTime = other.newFirstInstallTime;
            newLastUpdateTime = other.newLastUpdateTime;
        }

        boolean isTerminal() {
            return MouklisUpdateGuardianInternal.STATE_READY.equals(state)
                    || MouklisUpdateGuardianInternal.STATE_FAILED.equals(state);
        }

        MouklisUpdateGuardianInternal.Snapshot toDirectSnapshot() {
            return new MouklisUpdateGuardianInternal.Snapshot(sessionId, userId, packageName,
                    installerPackageName, state, progress, update, safeToCancel, launchBlocked,
                    blockedLaunchAttempts, MouklisUpdateGuardianInternal.PROTECTION_DIRECT,
                    packageName);
        }

        JSONObject toUiJson() {
            return buildUiJson(packageName, MouklisUpdateGuardianInternal.PROTECTION_DIRECT,
                    packageName, update, safeToCancel, launchBlocked);
        }

        JSONObject toDependencyUiJson(String dependentPackage) {
            return buildUiJson(dependentPackage,
                    MouklisUpdateGuardianInternal.PROTECTION_DEPENDENCY,
                    packageName, false /* dependent is protected, not being replaced */,
                    false /* cancel through the provider's direct record only */,
                    true);
        }

        JSONObject toInstallerGuardUiJson(String dependentPackage) {
            return buildUiJson(dependentPackage,
                    MouklisUpdateGuardianInternal.PROTECTION_INSTALLER_GUARD,
                    installerPackageName,
                    false /* visible target is protected, not the unknown child package */,
                    false /* anonymous/coordinator guard is never user-cancellable */,
                    true);
        }

        JSONObject toStabilizationUiJson(String dependentPackage,
                @Nullable String providerPackage) {
            return buildUiJson(dependentPackage,
                    MouklisUpdateGuardianInternal.PROTECTION_STABILIZATION,
                    providerPackage,
                    false /* stabilization protects the UI, it is not itself a package session */,
                    false /* there is no PackageInstaller session to cancel yet */,
                    launchBlocked);
        }

        private JSONObject buildUiJson(@Nullable String visiblePackageName,
                String protectionType, @Nullable String providerPackageName,
                boolean visibleUpdate, boolean visibleSafeToCancel, boolean visibleLaunchBlocked) {
            final JSONObject json = new JSONObject();
            try {
                json.put("sessionId", sessionId);
                json.put("userId", userId);
                json.put("installerUid", installerUid);
                json.put("installerPackageName", stringValue(installerPackageName));
                json.put("packageName", stringValue(visiblePackageName));
                json.put("providerPackageName", stringValue(providerPackageName));
                json.put("protectionType", protectionType);
                json.put("state", state);
                json.put("result", result);
                json.put("resultCode", resultCode);
                json.put("resultMessage", stringValue(resultMessage));
                json.put("progress", progress);
                json.put("update", visibleUpdate);
                json.put("safeToCancel", visibleSafeToCancel);
                json.put("launchBlocked", visibleLaunchBlocked);
                json.put("blockedLaunchAttempts", blockedLaunchAttempts);
                json.put("dependencyBlockedLaunchAttempts", dependencyBlockedLaunchAttempts);
                json.put("lastBlockedPackageName", stringValue(lastBlockedPackageName));
                json.put("createdAt", createdAt);
                json.put("installStartedAt", installStartedAt);
                json.put("commitStartedAt", commitStartedAt);
                json.put("replaceStartedAt", replaceStartedAt);
                json.put("finalizingStartedAt", finalizingStartedAt);
                json.put("finishedAt", finishedAt);
                json.put("lastChangedAt", lastChangedAt);
                json.put("targetVersionCode", targetVersionCode);
                json.put("oldVersionName", stringValue(oldVersionName));
                json.put("oldVersionCode", oldVersionCode);
                json.put("oldSourceDir", stringValue(oldSourceDir));
                json.put("newVersionName", stringValue(newVersionName));
                json.put("newVersionCode", newVersionCode);
                json.put("newSourceDir", stringValue(newSourceDir));
            } catch (Exception e) {
                Slog.e(TAG, "Unable to serialize Guardian UI record for session " + sessionId, e);
            }
            return json;
        }

        Properties toProperties() {
            final Properties p = new Properties();
            p.setProperty("format", "2");
            p.setProperty("sessionId", Integer.toString(sessionId));
            p.setProperty("userId", Integer.toString(userId));
            p.setProperty("installerUid", Integer.toString(installerUid));
            p.setProperty("installerPackageName", stringValue(installerPackageName));
            p.setProperty("packageName", stringValue(packageName));
            p.setProperty("state", state);
            p.setProperty("result", result);
            p.setProperty("resultCode", Integer.toString(resultCode));
            p.setProperty("resultMessage", stringValue(resultMessage));
            p.setProperty("progress", Float.toString(progress));
            p.setProperty("update", Boolean.toString(update));
            p.setProperty("safeToCancel", Boolean.toString(safeToCancel));
            p.setProperty("launchBlocked", Boolean.toString(launchBlocked));
            p.setProperty("blockedLaunchAttempts", Integer.toString(blockedLaunchAttempts));
            p.setProperty("dependencyBlockedLaunchAttempts",
                    Integer.toString(dependencyBlockedLaunchAttempts));
            p.setProperty("lastBlockedPackageName", stringValue(lastBlockedPackageName));
            p.setProperty("createdAt", Long.toString(createdAt));
            p.setProperty("installStartedAt", Long.toString(installStartedAt));
            p.setProperty("commitStartedAt", Long.toString(commitStartedAt));
            p.setProperty("replaceStartedAt", Long.toString(replaceStartedAt));
            p.setProperty("finalizingStartedAt", Long.toString(finalizingStartedAt));
            p.setProperty("finishedAt", Long.toString(finishedAt));
            p.setProperty("lastChangedAt", Long.toString(lastChangedAt));
            p.setProperty("targetVersionCode", Long.toString(targetVersionCode));
            p.setProperty("oldVersionName", stringValue(oldVersionName));
            p.setProperty("oldVersionCode", Long.toString(oldVersionCode));
            p.setProperty("oldSourceDir", stringValue(oldSourceDir));
            p.setProperty("oldFirstInstallTime", Long.toString(oldFirstInstallTime));
            p.setProperty("oldLastUpdateTime", Long.toString(oldLastUpdateTime));
            p.setProperty("newVersionName", stringValue(newVersionName));
            p.setProperty("newVersionCode", Long.toString(newVersionCode));
            p.setProperty("newSourceDir", stringValue(newSourceDir));
            p.setProperty("newFirstInstallTime", Long.toString(newFirstInstallTime));
            p.setProperty("newLastUpdateTime", Long.toString(newLastUpdateTime));
            return p;
        }

        static UpdateRecord fromProperties(Properties p) {
            final int sessionId = parseInt(p, "sessionId", -1);
            if (sessionId < 0) return null;
            final UpdateRecord r = new UpdateRecord(sessionId);
            r.userId = parseInt(p, "userId", 0);
            r.installerUid = parseInt(p, "installerUid", -1);
            r.installerPackageName = emptyToNull(p.getProperty("installerPackageName"));
            r.packageName = emptyToNull(p.getProperty("packageName"));
            r.state = p.getProperty("state",
                    MouklisUpdateGuardianInternal.STATE_SESSION_CREATED);
            r.result = p.getProperty("result", "IN_PROGRESS");
            r.resultCode = parseInt(p, "resultCode", 0);
            r.resultMessage = emptyToNull(p.getProperty("resultMessage"));
            r.progress = parseFloat(p, "progress", 0f);
            r.update = parseBoolean(p, "update", false);
            r.safeToCancel = parseBoolean(p, "safeToCancel", false);
            r.launchBlocked = parseBoolean(p, "launchBlocked", false);
            r.blockedLaunchAttempts = parseInt(p, "blockedLaunchAttempts", 0);
            r.dependencyBlockedLaunchAttempts =
                    parseInt(p, "dependencyBlockedLaunchAttempts", 0);
            r.lastBlockedPackageName = emptyToNull(p.getProperty("lastBlockedPackageName"));
            r.createdAt = parseLong(p, "createdAt", 0L);
            r.installStartedAt = parseLong(p, "installStartedAt", 0L);
            r.commitStartedAt = parseLong(p, "commitStartedAt", 0L);
            r.replaceStartedAt = parseLong(p, "replaceStartedAt", 0L);
            r.finalizingStartedAt = parseLong(p, "finalizingStartedAt", 0L);
            r.finishedAt = parseLong(p, "finishedAt", 0L);
            r.lastChangedAt = parseLong(p, "lastChangedAt", 0L);
            r.targetVersionCode = parseLong(p, "targetVersionCode", -1L);
            r.oldVersionName = emptyToNull(p.getProperty("oldVersionName"));
            r.oldVersionCode = parseLong(p, "oldVersionCode", -1L);
            r.oldSourceDir = emptyToNull(p.getProperty("oldSourceDir"));
            r.oldFirstInstallTime = parseLong(p, "oldFirstInstallTime", 0L);
            r.oldLastUpdateTime = parseLong(p, "oldLastUpdateTime", 0L);
            r.newVersionName = emptyToNull(p.getProperty("newVersionName"));
            r.newVersionCode = parseLong(p, "newVersionCode", -1L);
            r.newSourceDir = emptyToNull(p.getProperty("newSourceDir"));
            r.newFirstInstallTime = parseLong(p, "newFirstInstallTime", 0L);
            r.newLastUpdateTime = parseLong(p, "newLastUpdateTime", 0L);
            return r;
        }

        String toSummary() {
            return "session=" + sessionId
                    + " user=" + userId
                    + " package=" + stringValue(packageName)
                    + " installer=" + stringValue(installerPackageName)
                    + " state=" + state
                    + " progress=" + progress
                    + " update=" + update
                    + " safeToCancel=" + safeToCancel
                    + " launchBlocked=" + launchBlocked
                    + " blockedLaunches=" + blockedLaunchAttempts
                    + " dependencyBlockedLaunches=" + dependencyBlockedLaunchAttempts
                    + " lastBlockedPackage=" + stringValue(lastBlockedPackageName)
                    + " oldVersion=" + stringValue(oldVersionName) + "(" + oldVersionCode + ")"
                    + " targetVersionCode=" + targetVersionCode
                    + " newVersion=" + stringValue(newVersionName) + "(" + newVersionCode + ")"
                    + " result=" + result
                    + " resultCode=" + resultCode;
        }
    }
}
