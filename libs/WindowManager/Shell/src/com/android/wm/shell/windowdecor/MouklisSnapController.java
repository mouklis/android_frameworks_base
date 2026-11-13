/*
 * MouklisOS Snap Layouts controller.
 * Keeps WindowManager Shell as the authority for task bounds while MouklisOS Launcher renders
 * the desktop overlay UI.
 */
package com.android.wm.shell.windowdecor;

import static android.app.WindowConfiguration.WINDOWING_MODE_FREEFORM;
import static android.app.WindowConfiguration.WINDOWING_MODE_UNDEFINED;

import android.app.ActivityManager.RunningTaskInfo;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Rect;
import android.os.Build;
import android.provider.Settings;
import android.util.Slog;
import android.util.SparseArray;
import android.window.WindowContainerTransaction;

import com.android.wm.shell.ShellTaskOrganizer;
import com.android.wm.shell.common.DisplayLayout;

import java.lang.ref.WeakReference;

/** Package-private shared controller used by both Caption and DesktopMode window decorations. */
final class MouklisSnapController {
    private static final String TAG = "MouklisSnapLayouts";
    private static final String MOUKLIS_WORK_AREA_SETTING = "mouklis_desktop_work_area";
    private static final String SNAP_ACTIVE_PREFIX = "mouklis_snap_active_task_";
    private static final String SNAP_RESTORE_PREFIX = "mouklis_snap_restore_task_";

    private static final String ACTION_UI = "com.moklas.moklisos.snap.UI";
    private static final String ACTION_APPLY = "com.moklas.moklisos.snap.APPLY";
    private static final String LAUNCHER_PACKAGE = "com.moklas.moklisos";

    private static final String EXTRA_VISIBLE = "visible";
    private static final String EXTRA_MODE = "mode";
    private static final String EXTRA_TASK_ID = "taskId";
    private static final String EXTRA_LAYOUT = "layout";
    private static final String EXTRA_ZONE = "zone";
    private static final String EXTRA_ANCHOR_X = "anchorX";
    private static final String EXTRA_ANCHOR_Y = "anchorY";
    private static final String EXTRA_BAR_LEFT = "barLeft";
    private static final String EXTRA_BAR_TOP = "barTop";
    private static final String EXTRA_BAR_RIGHT = "barRight";
    private static final String EXTRA_BAR_BOTTOM = "barBottom";
    private static final String EXTRA_WORK_LEFT = "workLeft";
    private static final String EXTRA_WORK_TOP = "workTop";
    private static final String EXTRA_WORK_RIGHT = "workRight";
    private static final String EXTRA_WORK_BOTTOM = "workBottom";
    private static final String EXTRA_PREVIEW_LEFT = "previewLeft";
    private static final String EXTRA_PREVIEW_TOP = "previewTop";
    private static final String EXTRA_PREVIEW_RIGHT = "previewRight";
    private static final String EXTRA_PREVIEW_BOTTOM = "previewBottom";

    private static final String MODE_DRAG = "drag";
    private static final String MODE_HOVER = "hover";

    private static final SparseArray<SnapRecord> sRecords = new SparseArray<>();
    private static Context sContext;
    private static boolean sReceiverRegistered;

    private MouklisSnapController() {}

    static void register(WindowDecoration<?> decoration) {
        if (decoration == null || decoration.mTaskInfo == null) return;
        final int taskId = decoration.mTaskInfo.taskId;
        SnapRecord record = sRecords.get(taskId);
        if (record == null) {
            record = new SnapRecord(taskId);
            sRecords.put(taskId, record);
        }
        record.decoration = new WeakReference<>(decoration);
        if (isPersistentlySnapped(decoration.mContext, taskId)) {
            record.snapped = true;
            if (record.preSnapBounds.isEmpty()) {
                final Rect persisted = readPersistentRestoreBounds(decoration.mContext, taskId);
                if (persisted != null) record.preSnapBounds.set(persisted);
            }
        }
        ensureReceiver(decoration.mContext);
    }


    static void onDragStart(WindowDecoration<?> decoration, Rect startBounds) {
        if (decoration == null || decoration.mTaskInfo == null) return;
        register(decoration);
        final SnapRecord record = sRecords.get(decoration.mTaskInfo.taskId);
        if (record == null || startBounds == null || startBounds.isEmpty()) return;
        if (!record.snapped) {
            record.dragStartBounds.set(startBounds);
        }
    }

    static void onDragMove(WindowDecoration<?> decoration, float x, float y) {
        if (decoration == null || decoration.mTaskInfo == null) return;
        register(decoration);
        final SnapRecord record = sRecords.get(decoration.mTaskInfo.taskId);
        if (record == null) return;

        final SnapGeometry geometry = geometryFor(decoration);
        if (geometry == null) return;

        final int activationBand = dp(decoration.mContext, 30f);
        final int exitBand = dp(decoration.mContext, 38f);
        final boolean shouldEnter = y <= geometry.work.top + activationBand;
        final boolean shouldStay = record.dragVisible && y <= geometry.bar.bottom + exitBand;
        if (!shouldEnter && !shouldStay) {
            if (record.dragVisible) {
                resetDragUi(record, true);
            }
            return;
        }

        record.dragVisible = true;
        final SnapHit hit = hitTest(geometry, x, y);
        final int layout = hit != null ? hit.layout : -1;
        final int zone = hit != null ? hit.zone : -1;
        if (record.lastLayout == layout && record.lastZone == zone && record.dragUiSent) {
            return;
        }

        record.lastLayout = layout;
        record.lastZone = zone;
        record.dragUiSent = true;
        final Rect preview = hit != null
                ? targetRect(geometry.work, layout, zone, dp(decoration.mContext, 6f))
                : new Rect();
        sendUi(decoration, true, MODE_DRAG, layout, zone, 0, 0,
                geometry.bar, geometry.work, preview);
    }

    /** Returns true when release selected a valid snap target and Shell applied it. */
    static boolean onDragEnd(WindowDecoration<?> decoration, float x, float y) {
        if (decoration == null || decoration.mTaskInfo == null) return false;
        register(decoration);
        final SnapRecord record = sRecords.get(decoration.mTaskInfo.taskId);
        final SnapGeometry geometry = geometryFor(decoration);
        if (record == null || geometry == null) return false;

        final SnapHit hit = hitTest(geometry, x, y);
        final boolean applied = record.dragVisible && hit != null
                && applySnap(decoration, hit.layout, hit.zone);
        resetDragUi(record, true);
        if (!applied) {
            record.dragStartBounds.setEmpty();
        }
        return applied;
    }

    /**
     * If a snapped task starts a real caption drag, restore its pre-snap size under the pointer.
     * The caller uses the returned Rect as the new drag-start bounds before applying movement.
     */
    static Rect consumeUnsnapBounds(WindowDecoration<?> decoration, float pointerX, float pointerY) {
        if (decoration == null || decoration.mTaskInfo == null) return null;
        register(decoration);
        final SnapRecord record = sRecords.get(decoration.mTaskInfo.taskId);
        if (record == null) return null;

        final Rect persisted = readPersistentRestoreBounds(
                decoration.mContext, decoration.mTaskInfo.taskId);
        final boolean snapped = record.snapped
                || isPersistentlySnapped(decoration.mContext, decoration.mTaskInfo.taskId);
        final Rect restoreSource = persisted != null && !persisted.isEmpty()
                ? new Rect(persisted)
                : (!record.preSnapBounds.isEmpty() ? new Rect(record.preSnapBounds) : null);
        if (!snapped || restoreSource == null || restoreSource.isEmpty()) return null;

        final RunningTaskInfo info = currentInfo(decoration);
        if (info == null) return null;
        final Rect current = info.getConfiguration().windowConfiguration.getBounds();
        if (current == null || current.isEmpty()) return null;

        final Rect work = workArea(decoration);
        if (work == null || work.isEmpty()) return null;

        final Rect original = new Rect(restoreSource);
        final float ratioX = clamp01((pointerX - current.left) / Math.max(1f, current.width()));
        final float ratioY = clamp01((pointerY - current.top) / Math.max(1f, current.height()));

        int left = Math.round(pointerX - original.width() * ratioX);
        int top = Math.round(pointerY - original.height() * ratioY);
        if (original.width() <= work.width()) {
            left = clamp(left, work.left, work.right - original.width());
        } else {
            left = work.left;
        }
        if (original.height() <= work.height()) {
            top = clamp(top, work.top, work.bottom - original.height());
        } else {
            top = work.top;
        }
        original.offsetTo(left, top);

        record.snapped = false;
        record.dragStartBounds.set(original);
        record.preSnapBounds.setEmpty();
        clearPersistentSnapState(decoration.mContext, record.taskId);
        resetDragUi(record, true);
        Slog.i(TAG, "unsnap task=" + record.taskId + " -> " + original);
        return original;
    }

    static void showHover(WindowDecoration<?> decoration, int anchorX, int anchorY) {
        if (decoration == null || decoration.mTaskInfo == null) return;
        register(decoration);
        final Rect work = workArea(decoration);
        if (work == null) return;
        sendUi(decoration, true, MODE_HOVER, -1, -1, anchorX, anchorY,
                new Rect(), work, new Rect());
    }

    static void dismissUi() {
        if (sContext == null) return;
        final Intent intent = new Intent(ACTION_UI)
                .setPackage(LAUNCHER_PACKAGE)
                .putExtra(EXTRA_VISIBLE, false);
        sContext.sendBroadcast(intent);
    }

    static void requestHoverDismiss() {
        if (sContext == null) return;
        final Intent intent = new Intent(ACTION_UI)
                .setPackage(LAUNCHER_PACKAGE)
                .putExtra(EXTRA_VISIBLE, false)
                .putExtra("hoverExit", true);
        sContext.sendBroadcast(intent);
    }

    private static boolean applySnap(WindowDecoration<?> decoration, int layout, int zone) {
        final RunningTaskInfo info = currentInfo(decoration);
        if (info == null || info.token == null) return false;
        final Rect work = workArea(decoration);
        if (work == null || work.isEmpty()) return false;
        final Rect target = targetRect(work, layout, zone, dp(decoration.mContext, 6f));
        if (target == null || target.isEmpty()) return false;

        register(decoration);
        final SnapRecord record = sRecords.get(info.taskId);
        final Rect persistentRestore = readPersistentRestoreBounds(
                decoration.mContext, info.taskId);
        final boolean alreadyPersistentlySnapped = isPersistentlySnapped(
                decoration.mContext, info.taskId);
        Rect restoreBounds = persistentRestore != null ? new Rect(persistentRestore) : null;

        // Never replace the original pre-snap geometry with another Snap rectangle after a
        // decoration/task recreation. The persistent restore rectangle is the source of truth
        // for the whole Snap session, including transitions between different layouts/zones.
        if (record != null && !record.snapped && !alreadyPersistentlySnapped) {
            if (!record.dragStartBounds.isEmpty()) {
                record.preSnapBounds.set(record.dragStartBounds);
            } else {
                final Rect current = info.getConfiguration().windowConfiguration.getBounds();
                if (current != null && !current.isEmpty()) {
                    record.preSnapBounds.set(current);
                }
            }
            if (restoreBounds == null && !record.preSnapBounds.isEmpty()) {
                restoreBounds = new Rect(record.preSnapBounds);
            }
        }
        if (restoreBounds == null || restoreBounds.isEmpty()) {
            final Rect current = info.getConfiguration().windowConfiguration.getBounds();
            if (current != null && !current.isEmpty()) restoreBounds = new Rect(current);
        }
        if (restoreBounds != null && !restoreBounds.isEmpty()) {
            writePersistentSnapState(decoration.mContext, info.taskId, restoreBounds);
        }

        final int displayMode = info.configuration.windowConfiguration.getDisplayWindowingMode();
        final WindowContainerTransaction wct = new WindowContainerTransaction();
        wct.setWindowingMode(info.token,
                displayMode == WINDOWING_MODE_FREEFORM
                        ? WINDOWING_MODE_UNDEFINED : WINDOWING_MODE_FREEFORM);
        wct.setBounds(info.token, target);
        wct.reorder(info.token, true);
        decoration.mTaskOrganizer.applyTransaction(wct);

        if (record != null) {
            record.snapped = true;
            record.dragStartBounds.setEmpty();
            record.lastLayout = layout;
            record.lastZone = zone;
        }
        dismissUi();
        Slog.i(TAG, "snap task=" + info.taskId + " layout=" + layout + " zone=" + zone
                + " bounds=" + target);
        return true;
    }

    private static String activeKey(int taskId) {
        return SNAP_ACTIVE_PREFIX + taskId;
    }

    private static String restoreKey(int taskId) {
        return SNAP_RESTORE_PREFIX + taskId;
    }

    private static boolean isPersistentlySnapped(Context context, int taskId) {
        if (context == null || taskId < 0) return false;
        return Settings.Global.getInt(context.getContentResolver(), activeKey(taskId), 0) == 1;
    }

    private static Rect readPersistentRestoreBounds(Context context, int taskId) {
        if (context == null || taskId < 0) return null;
        final String raw = Settings.Global.getString(
                context.getContentResolver(), restoreKey(taskId));
        if (raw == null || raw.isEmpty()) return null;
        final String[] p = raw.split(",", -1);
        if (p.length != 4) return null;
        try {
            final Rect rect = new Rect(
                    Integer.parseInt(p[0].trim()),
                    Integer.parseInt(p[1].trim()),
                    Integer.parseInt(p[2].trim()),
                    Integer.parseInt(p[3].trim()));
            return rect.isEmpty() ? null : rect;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static void writePersistentSnapState(Context context, int taskId, Rect bounds) {
        if (context == null || taskId < 0 || bounds == null || bounds.isEmpty()) return;
        if (Settings.Global.getString(context.getContentResolver(), restoreKey(taskId)) == null) {
            Settings.Global.putString(context.getContentResolver(), restoreKey(taskId),
                    bounds.left + "," + bounds.top + "," + bounds.right + "," + bounds.bottom);
        }
        Settings.Global.putInt(context.getContentResolver(), activeKey(taskId), 1);
    }

    private static void clearPersistentSnapState(Context context, int taskId) {
        if (context == null || taskId < 0) return;
        Settings.Global.putInt(context.getContentResolver(), activeKey(taskId), 0);
        Settings.Global.putString(context.getContentResolver(), restoreKey(taskId), null);
    }

    private static void ensureReceiver(Context context) {
        if (sReceiverRegistered || context == null) return;
        sContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        final IntentFilter filter = new IntentFilter(ACTION_APPLY);
        final BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                if (intent == null || !ACTION_APPLY.equals(intent.getAction())) return;
                final int taskId = intent.getIntExtra(EXTRA_TASK_ID, -1);
                final int layout = intent.getIntExtra(EXTRA_LAYOUT, -1);
                final int zone = intent.getIntExtra(EXTRA_ZONE, -1);
                final SnapRecord record = sRecords.get(taskId);
                final WindowDecoration<?> decoration = decorationOf(record);
                if (decoration == null) {
                    Slog.w(TAG, "snap apply ignored: no live decoration task=" + taskId);
                    dismissUi();
                    return;
                }
                applySnap(decoration, layout, zone);
            }
        };
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            sContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            sContext.registerReceiver(receiver, filter);
        }
        sReceiverRegistered = true;
        Slog.i(TAG, "snap receiver registered");
    }

    private static RunningTaskInfo currentInfo(WindowDecoration<?> decoration) {
        if (decoration == null || decoration.mTaskInfo == null) return null;
        final ShellTaskOrganizer organizer = decoration.mTaskOrganizer;
        if (organizer != null) {
            final RunningTaskInfo info = organizer.getRunningTaskInfo(decoration.mTaskInfo.taskId);
            if (info != null) return info;
        }
        return decoration.mTaskInfo;
    }

    private static WindowDecoration<?> decorationOf(SnapRecord record) {
        if (record == null || record.decoration == null) return null;
        return record.decoration.get();
    }

    private static void resetDragUi(SnapRecord record, boolean notifyLauncher) {
        if (record == null) return;
        final boolean wasVisible = record.dragVisible || record.dragUiSent;
        record.dragVisible = false;
        record.dragUiSent = false;
        record.lastLayout = -1;
        record.lastZone = -1;
        if (notifyLauncher && wasVisible) dismissUi();
    }

    private static SnapGeometry geometryFor(WindowDecoration<?> decoration) {
        final Rect work = workArea(decoration);
        if (work == null || work.isEmpty()) return null;
        final int margin = dp(decoration.mContext, 12f);
        final int desiredWidth = dp(decoration.mContext, 760f);
        final int minWidth = dp(decoration.mContext, 420f);
        final int available = Math.max(1, work.width() - margin * 2);
        final int barWidth = Math.min(desiredWidth, available);
        if (barWidth < Math.min(minWidth, available)) return null;
        final int barHeight = dp(decoration.mContext, 72f);
        final int left = work.left + (work.width() - barWidth) / 2;
        final int top = work.top + dp(decoration.mContext, 8f);
        final Rect bar = new Rect(left, top, left + barWidth, top + barHeight);
        return new SnapGeometry(work, bar);
    }

    private static Rect workArea(WindowDecoration<?> decoration) {
        if (decoration == null || decoration.mDisplay == null) return null;
        final DisplayLayout displayLayout = decoration.mDisplayController
                .getDisplayLayout(decoration.mDisplay.getDisplayId());
        if (displayLayout == null) return null;
        final Rect bounds = new Rect();
        displayLayout.getStableBounds(bounds);

        final String raw = Settings.Global.getString(
                decoration.mContext.getContentResolver(), MOUKLIS_WORK_AREA_SETTING);
        if (raw != null) {
            final String[] parts = raw.split(",", -1);
            if (parts.length == 2) {
                try {
                    final int top = Integer.parseInt(parts[0].trim());
                    final int bottom = Integer.parseInt(parts[1].trim());
                    if (top >= 0 && bottom >= 0 && top + bottom < displayLayout.height()) {
                        bounds.top = top;
                        bounds.bottom = displayLayout.height() - bottom;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return bounds;
    }

    private static SnapHit hitTest(SnapGeometry geometry, float x, float y) {
        if (geometry == null || !geometry.bar.contains((int) x, (int) y)) return null;
        final int padding = Math.max(1, Math.round(geometry.bar.height() * 0.11f));
        final int gap = Math.max(1, Math.round(geometry.bar.height() * 0.11f));
        final int contentWidth = geometry.bar.width() - padding * 2 - gap * 5;
        if (contentWidth <= 0) return null;
        final float tileWidth = contentWidth / 6f;
        final float localX = x - geometry.bar.left - padding;
        final float localY = y - geometry.bar.top - padding;
        if (localX < 0 || localY < 0 || localY > geometry.bar.height() - padding * 2) return null;

        for (int layout = 0; layout < 6; layout++) {
            final float tileLeft = layout * (tileWidth + gap);
            final float tileRight = tileLeft + tileWidth;
            if (localX >= tileLeft && localX <= tileRight) {
                final float nx = clamp01((localX - tileLeft) / Math.max(1f, tileWidth));
                final float ny = clamp01(localY / Math.max(1f, geometry.bar.height() - padding * 2));
                return new SnapHit(layout, zoneFor(layout, nx, ny));
            }
        }
        return null;
    }

    private static int zoneFor(int layout, float x, float y) {
        switch (layout) {
            case 0: return x < 0.5f ? 0 : 1;
            case 1: return x < (1f / 3f) ? 0 : 1;
            case 2: return x < (2f / 3f) ? 0 : 1;
            case 3:
                if (x < (1f / 3f)) return 0;
                if (x < (2f / 3f)) return 1;
                return 2;
            case 4:
                if (x < 0.5f) return 0;
                return y < 0.5f ? 1 : 2;
            default:
                if (y < 0.5f) return x < 0.5f ? 0 : 1;
                return x < 0.5f ? 2 : 3;
        }
    }

    private static Rect targetRect(Rect work, int layout, int zone, int gap) {
        if (work == null || work.isEmpty() || layout < 0 || layout > 5) return null;
        float left;
        float top;
        float right;
        float bottom;
        switch (layout) {
            case 0:
                if (zone < 0 || zone > 1) return null;
                left = zone == 0 ? 0f : 0.5f; top = 0f;
                right = zone == 0 ? 0.5f : 1f; bottom = 1f;
                break;
            case 1:
                if (zone < 0 || zone > 1) return null;
                left = zone == 0 ? 0f : 1f / 3f; top = 0f;
                right = zone == 0 ? 1f / 3f : 1f; bottom = 1f;
                break;
            case 2:
                if (zone < 0 || zone > 1) return null;
                left = zone == 0 ? 0f : 2f / 3f; top = 0f;
                right = zone == 0 ? 2f / 3f : 1f; bottom = 1f;
                break;
            case 3:
                if (zone < 0 || zone > 2) return null;
                left = zone / 3f; top = 0f; right = (zone + 1f) / 3f; bottom = 1f;
                break;
            case 4:
                if (zone < 0 || zone > 2) return null;
                if (zone == 0) {
                    left = 0f; top = 0f; right = 0.5f; bottom = 1f;
                } else if (zone == 1) {
                    left = 0.5f; top = 0f; right = 1f; bottom = 0.5f;
                } else {
                    left = 0.5f; top = 0.5f; right = 1f; bottom = 1f;
                }
                break;
            default:
                if (zone < 0 || zone > 3) return null;
                left = (zone % 2) * 0.5f;
                right = left + 0.5f;
                top = (zone / 2) * 0.5f;
                bottom = top + 0.5f;
                break;
        }

        final int width = Math.max(1, work.width());
        final int height = Math.max(1, work.height());
        int l = work.left + Math.round(width * left);
        int t = work.top + Math.round(height * top);
        int r = work.left + Math.round(width * right);
        int b = work.top + Math.round(height * bottom);
        if (left > 0f) l += gap / 2;
        if (right < 1f) r -= gap / 2;
        if (top > 0f) t += gap / 2;
        if (bottom < 1f) b -= gap / 2;
        return new Rect(l, t, r, b);
    }

    private static void sendUi(WindowDecoration<?> decoration, boolean visible, String mode,
            int layout, int zone, int anchorX, int anchorY, Rect bar, Rect work, Rect preview) {
        final Context context = decoration != null ? decoration.mContext : sContext;
        if (context == null) return;
        final Intent intent = new Intent(ACTION_UI).setPackage(LAUNCHER_PACKAGE)
                .putExtra(EXTRA_VISIBLE, visible)
                .putExtra(EXTRA_MODE, mode)
                .putExtra(EXTRA_TASK_ID,
                        decoration != null && decoration.mTaskInfo != null
                                ? decoration.mTaskInfo.taskId : -1)
                .putExtra(EXTRA_LAYOUT, layout)
                .putExtra(EXTRA_ZONE, zone)
                .putExtra(EXTRA_ANCHOR_X, anchorX)
                .putExtra(EXTRA_ANCHOR_Y, anchorY)
                .putExtra(EXTRA_BAR_LEFT, bar.left)
                .putExtra(EXTRA_BAR_TOP, bar.top)
                .putExtra(EXTRA_BAR_RIGHT, bar.right)
                .putExtra(EXTRA_BAR_BOTTOM, bar.bottom)
                .putExtra(EXTRA_WORK_LEFT, work.left)
                .putExtra(EXTRA_WORK_TOP, work.top)
                .putExtra(EXTRA_WORK_RIGHT, work.right)
                .putExtra(EXTRA_WORK_BOTTOM, work.bottom)
                .putExtra(EXTRA_PREVIEW_LEFT, preview.left)
                .putExtra(EXTRA_PREVIEW_TOP, preview.top)
                .putExtra(EXTRA_PREVIEW_RIGHT, preview.right)
                .putExtra(EXTRA_PREVIEW_BOTTOM, preview.bottom);
        context.sendBroadcast(intent);
    }

    private static int dp(Context context, float value) {
        final float density = context != null
                ? Math.max(1f, context.getResources().getDisplayMetrics().density) : 1f;
        return Math.max(1, Math.round(value * density));
    }

    private static int clamp(int value, int min, int max) {
        if (max < min) return min;
        return Math.max(min, Math.min(max, value));
    }

    private static float clamp01(float value) {
        return Math.max(0f, Math.min(1f, value));
    }

    private static final class SnapGeometry {
        final Rect work;
        final Rect bar;
        SnapGeometry(Rect work, Rect bar) {
            this.work = new Rect(work);
            this.bar = new Rect(bar);
        }
    }

    private static final class SnapHit {
        final int layout;
        final int zone;
        SnapHit(int layout, int zone) {
            this.layout = layout;
            this.zone = zone;
        }
    }

    private static final class SnapRecord {
        final int taskId;
        WeakReference<WindowDecoration<?>> decoration;
        final Rect preSnapBounds = new Rect();
        final Rect dragStartBounds = new Rect();
        boolean snapped;
        boolean dragVisible;
        boolean dragUiSent;
        int lastLayout = -1;
        int lastZone = -1;

        SnapRecord(int taskId) {
            this.taskId = taskId;
        }
    }
}
