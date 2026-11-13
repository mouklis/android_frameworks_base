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

import java.io.PrintWriter;

/**
 * Local system_server contract for Mouklis Update Guardian.
 *
 * <p>The Package Manager side reports trusted package-install transitions here. WindowManager
 * queries the same source of truth for foreground launch protection. Dependency protection is
 * resolved inside system_server, so the user-facing launcher never decides on its own whether a
 * package is safe to launch.</p>
 */
public abstract class MouklisUpdateGuardianInternal {
    public static final String STATE_SESSION_CREATED = "SESSION_CREATED";
    public static final String STATE_PREPARING = "PREPARING";
    public static final String STATE_INSTALLING = "INSTALLING";
    public static final String STATE_COMMITTING = "COMMITTING";
    public static final String STATE_REPLACING = "REPLACING";
    public static final String STATE_FINALIZING = "FINALIZING";
    public static final String STATE_STABILIZING = "STABILIZING";
    public static final String STATE_READY = "READY";
    public static final String STATE_FAILED = "FAILED";

    public static final String PROTECTION_DIRECT = "DIRECT";
    public static final String PROTECTION_DEPENDENCY = "DEPENDENCY";
    public static final String PROTECTION_INSTALLER_GUARD = "INSTALLER_GUARD";
    public static final String PROTECTION_STABILIZATION = "STABILIZATION";

    /** Immutable package identity captured at a known point in the install lifecycle. */
    public static final class PackageIdentity {
        @Nullable public final String packageName;
        @Nullable public final String versionName;
        public final long versionCode;
        @Nullable public final String sourceDir;
        public final long firstInstallTime;
        public final long lastUpdateTime;

        public PackageIdentity(@Nullable String packageName, @Nullable String versionName,
                long versionCode, @Nullable String sourceDir, long firstInstallTime,
                long lastUpdateTime) {
            this.packageName = packageName;
            this.versionName = versionName;
            this.versionCode = versionCode;
            this.sourceDir = sourceDir;
            this.firstInstallTime = firstInstallTime;
            this.lastUpdateTime = lastUpdateTime;
        }
    }

    /** Read-only snapshot used by PackageInstaller, WindowManager and launcher UI integration. */
    public static final class Snapshot {
        public final int sessionId;
        public final int userId;
        @Nullable public final String packageName;
        @Nullable public final String installerPackageName;
        public final String state;
        public final float progress;
        public final boolean update;
        public final boolean safeToCancel;
        public final boolean launchBlocked;
        public final int blockedLaunchAttempts;
        public final String protectionType;
        @Nullable public final String providerPackageName;

        Snapshot(int sessionId, int userId, @Nullable String packageName,
                @Nullable String installerPackageName, String state, float progress,
                boolean update, boolean safeToCancel, boolean launchBlocked,
                int blockedLaunchAttempts, String protectionType,
                @Nullable String providerPackageName) {
            this.sessionId = sessionId;
            this.userId = userId;
            this.packageName = packageName;
            this.installerPackageName = installerPackageName;
            this.state = state;
            this.progress = progress;
            this.update = update;
            this.safeToCancel = safeToCancel;
            this.launchBlocked = launchBlocked;
            this.blockedLaunchAttempts = blockedLaunchAttempts;
            this.protectionType = protectionType;
            this.providerPackageName = providerPackageName;
        }
    }

    public abstract void onSessionCreated(int sessionId, int userId, int installerUid,
            @Nullable String installerPackageName, @Nullable String packageHint,
            long createdMillis, @Nullable PackageIdentity oldIdentity);

    public abstract void onSessionProgressChanged(int sessionId, float progress);

    public abstract void onSessionInstalling(int sessionId, @Nullable String packageName,
            long targetVersionCode, @Nullable PackageIdentity oldIdentity,
            long committedMillis);

    public abstract void onPackageCommitStarted(String packageName, boolean replacing);

    public abstract void onPackageReplacing(String packageName);

    public abstract void onPackageFinalizing(String packageName);

    public abstract void onSessionFinished(int sessionId, boolean success, int resultCode,
            @Nullable String resultMessage, @Nullable PackageIdentity finalIdentity);

    /** Direct PackageInstaller state only. Used by the guarded cancel path. */
    @Nullable
    public abstract Snapshot getActiveUpdate(String packageName, int userId);

    /**
     * Foreground launch protection state. May represent either the package's own update or an
     * active provider package declared as a dependency in MouklisOS policy.
     */
    @Nullable
    public abstract Snapshot getLaunchProtection(String packageName, int userId);

    public abstract boolean shouldBlockUserLaunch(String packageName, int userId);

    public abstract void noteBlockedUserLaunch(String packageName, int userId);

    public abstract void dump(PrintWriter pw);
}
