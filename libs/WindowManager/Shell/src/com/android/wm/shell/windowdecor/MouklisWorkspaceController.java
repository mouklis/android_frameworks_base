package com.android.wm.shell.windowdecor;

import android.app.ActivityManager.RunningTaskInfo;
import android.app.ActivityTaskManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.ColorSpace;
import android.hardware.HardwareBuffer;
import android.os.IBinder;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.SparseIntArray;
import android.view.SurfaceControl;
import android.window.WindowContainerTransaction;

import com.android.wm.shell.ShellTaskOrganizer;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;

/**
 * MouklisOS virtual-workspace backend hosted inside WindowManager Shell.
 *
 * The launcher owns workspace metadata/UI only. ShellTaskOrganizer owns task visibility, so
 * switching workspaces never routes through minimize/restore, moveTaskToBack, resize, or relaunch.
 * This preserves freeform bounds and windowing mode exactly.
 *
 * The controller also captures the real composed display before Overview opens and returns a
 * reduced JPEG to the launcher. Capture therefore runs from the system Shell process instead of
 * relying on hidden-API reflection from the launcher process.
 */
public final class MouklisWorkspaceController {
    private static final String TAG = "MouklisWorkspace";

    private static final String ACTION_SYNC = "com.moklas.moklisos.workspace.SYNC";
    private static final String ACTION_CAPTURE_REQUEST =
            "com.moklas.moklisos.workspace.CAPTURE_REQUEST";
    private static final String ACTION_CAPTURE_RESULT =
            "com.moklas.moklisos.workspace.CAPTURE_RESULT";
    private static final String ACTION_TASK_PREVIEW_REQUEST =
            "com.moklas.moklisos.workspace.TASK_PREVIEW_REQUEST";
    private static final String ACTION_TASK_PREVIEW_RESULT =
            "com.moklas.moklisos.workspace.TASK_PREVIEW_RESULT";
    private static final String ACTION_FOCUS_TASK =
            "com.moklas.moklisos.workspace.FOCUS_TASK";
    private static final String ACTION_CLOSE_TASK =
            "com.moklas.moklisos.workspace.CLOSE_TASK";

    private static final String EXTRA_TASK_IDS = "taskIds";
    private static final String EXTRA_WORKSPACE_IDS = "workspaceIds";
    private static final String EXTRA_ACTIVE_WORKSPACE = "activeWorkspace";
    private static final String EXTRA_VISIBLE_TASK_IDS = "visibleTaskIds";
    private static final String EXTRA_TASK_ID = "taskId";
    private static final String EXTRA_DESKTOP_ID = "desktopId";
    private static final String EXTRA_JPEG = "jpeg";

    private static final int CAPTURE_MAX_WIDTH = 1280;
    private static final int CAPTURE_MAX_HEIGHT = 720;
    private static final int JPEG_QUALITY = 82;
    // Overview previews are large enough to be read like PC window thumbnails, so keep more
    // source detail than the old RC1 values while still staying safely below binder limits.
    private static final int TASK_PREVIEW_MAX_WIDTH = 900;
    private static final int TASK_PREVIEW_MAX_HEIGHT = 560;
    private static final int TASK_PREVIEW_JPEG_QUALITY = 90;

    private static MouklisWorkspaceController sInstance;

    private final Context mContext;
    private final ShellTaskOrganizer mTaskOrganizer;
    private final SparseIntArray mTaskWorkspaces = new SparseIntArray();
    private int mActiveWorkspace = 1;

    public static synchronized void ensureRegistered(
            Context context, ShellTaskOrganizer taskOrganizer) {
        if (sInstance != null) return;
        sInstance = new MouklisWorkspaceController(context, taskOrganizer);
    }

    private MouklisWorkspaceController(Context context, ShellTaskOrganizer taskOrganizer) {
        mContext = context.getApplicationContext();
        mTaskOrganizer = taskOrganizer;

        final IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_SYNC);
        filter.addAction(ACTION_CAPTURE_REQUEST);
        filter.addAction(ACTION_TASK_PREVIEW_REQUEST);
        filter.addAction(ACTION_FOCUS_TASK);
        filter.addAction(ACTION_CLOSE_TASK);
        mContext.registerReceiver(mReceiver, filter, Context.RECEIVER_EXPORTED);
        Log.i(TAG, "registered");
    }

    private final BroadcastReceiver mReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            final String action = intent.getAction();
            if (ACTION_SYNC.equals(action)) {
                handleSync(intent);
            } else if (ACTION_CAPTURE_REQUEST.equals(action)) {
                final int desktopId = intent.getIntExtra(EXTRA_DESKTOP_ID, -1);
                captureAndReply(desktopId);
            } else if (ACTION_TASK_PREVIEW_REQUEST.equals(action)) {
                final int[] taskIds = intent.getIntArrayExtra(EXTRA_TASK_IDS);
                captureTaskPreviews(taskIds);
            } else if (ACTION_FOCUS_TASK.equals(action)) {
                focusTask(intent.getIntExtra(EXTRA_TASK_ID, -1));
            } else if (ACTION_CLOSE_TASK.equals(action)) {
                closeTask(intent.getIntExtra(EXTRA_TASK_ID, -1));
            }
        }
    };

    private void handleSync(Intent intent) {
        final int[] taskIds = intent.getIntArrayExtra(EXTRA_TASK_IDS);
        final int[] workspaceIds = intent.getIntArrayExtra(EXTRA_WORKSPACE_IDS);
        final int[] visibleTaskIds = intent.getIntArrayExtra(EXTRA_VISIBLE_TASK_IDS);
        final int active = intent.getIntExtra(EXTRA_ACTIVE_WORKSPACE, 1);
        if (taskIds == null || workspaceIds == null || taskIds.length != workspaceIds.length) {
            Log.w(TAG, "Ignoring malformed workspace sync");
            return;
        }

        final Set<Integer> nextTaskIds = new HashSet<>();
        for (int taskId : taskIds) nextTaskIds.add(taskId);

        final WindowContainerTransaction wct = new WindowContainerTransaction();
        boolean changed = false;

        // If a task stops being workspace-managed, release any old forced-hidden state first.
        for (int i = 0; i < mTaskWorkspaces.size(); i++) {
            final int taskId = mTaskWorkspaces.keyAt(i);
            if (nextTaskIds.contains(taskId)) continue;
            final RunningTaskInfo info = mTaskOrganizer.getRunningTaskInfo(taskId);
            if (info != null && info.token != null) {
                wct.setHidden(info.token, false);
                changed = true;
            }
        }

        final boolean workspaceChanged = active != mActiveWorkspace;

        mTaskWorkspaces.clear();
        for (int i = 0; i < taskIds.length; i++) {
            if (taskIds[i] > 0 && workspaceIds[i] > 0) {
                mTaskWorkspaces.put(taskIds[i], workspaceIds[i]);
            }
        }
        mActiveWorkspace = Math.max(1, active);

        final Set<Integer> visibleOnTarget = new HashSet<>();
        if (visibleTaskIds != null) {
            for (int taskId : visibleTaskIds) visibleOnTarget.add(taskId);
        }

        for (int i = 0; i < mTaskWorkspaces.size(); i++) {
            final int taskId = mTaskWorkspaces.keyAt(i);
            final int workspace = mTaskWorkspaces.valueAt(i);
            final RunningTaskInfo info = mTaskOrganizer.getRunningTaskInfo(taskId);
            if (info == null || info.token == null) continue;

            // Workspace-hidden is a separate state from user-minimized. We only force-hide tasks
            // that belong to another workspace; becoming active clears that forced-hidden bit.
            wct.setHidden(info.token, workspace != mActiveWorkspace);
            changed = true;
        }

        // IMPORTANT: never reorder all visible tasks on every launcher refresh. Doing so steals
        // focus from the user's current window and can pull a Mouklis-minimized surface back above
        // other windows. Rebuild the workspace Z-order only when the workspace actually changes.
        // Also preserve the motion engine's explicit user-minimized state across workspace switches.
        if (workspaceChanged) {
            // taskIds arrive in ActivityManager top-to-bottom order, so reorder bottom-to-top and
            // keep the former front window applied last.
            for (int i = taskIds.length - 1; i >= 0; i--) {
                if (workspaceIds[i] != mActiveWorkspace
                        || !visibleOnTarget.contains(taskIds[i])
                        || WindowDecoration.isMouklisTaskMinimized(taskIds[i])) {
                    continue;
                }
                final RunningTaskInfo info = mTaskOrganizer.getRunningTaskInfo(taskIds[i]);
                if (info == null || info.token == null) continue;
                wct.reorder(info.token, true);
                changed = true;
            }
        }

        if (changed) {
            try {
                mTaskOrganizer.applyTransaction(wct);
                Log.d(TAG, "workspace=" + mActiveWorkspace + " tasks=" + mTaskWorkspaces.size());
            } catch (Throwable t) {
                Log.e(TAG, "Unable to apply workspace visibility", t);
            }
        }
    }

    private void focusTask(final int taskId) {
        if (taskId <= 0) return;
        final RunningTaskInfo info = mTaskOrganizer.getRunningTaskInfo(taskId);
        if (info == null || info.token == null) return;
        try {
            // Clicking a deliberately minimized window means restore, not a raw reorder. This keeps
            // MouklisWindowMotion's transform/state coherent and prevents a "focused in taskbar but
            // still tiny/hidden" task.
            if (WindowDecoration.restoreMouklisTaskIfMinimized(taskId)) {
                return;
            }
            final WindowContainerTransaction wct = new WindowContainerTransaction();
            wct.setHidden(info.token, false);
            wct.reorder(info.token, true);
            mTaskOrganizer.applyTransaction(wct);
        } catch (Throwable t) {
            Log.e(TAG, "Unable to focus task=" + taskId, t);
        }
    }

    private void closeTask(final int taskId) {
        if (taskId <= 0) return;
        try {
            // Closing from Overview is a real task close, not minimize and not workspace hiding.
            ActivityTaskManager.getService().removeTask(taskId);
            mTaskWorkspaces.delete(taskId);
            Log.d(TAG, "closed task=" + taskId + " from Overview");
        } catch (Throwable t) {
            Log.e(TAG, "Unable to close task=" + taskId, t);
        }
    }

    private void captureTaskPreviews(final int[] taskIds) {
        if (taskIds == null || taskIds.length == 0) return;
        new Thread(() -> {
            for (int taskId : taskIds) {
                if (taskId <= 0 || mTaskOrganizer.getRunningTaskInfo(taskId) == null) continue;
                byte[] jpeg = null;
                try {
                    final Bitmap bitmap = captureTaskSnapshotBitmap(taskId);
                    if (bitmap != null) {
                        final ByteArrayOutputStream out = new ByteArrayOutputStream(48 * 1024);
                        bitmap.compress(Bitmap.CompressFormat.JPEG, TASK_PREVIEW_JPEG_QUALITY, out);
                        jpeg = out.toByteArray();
                        bitmap.recycle();
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Task preview failed task=" + taskId, t);
                }
                if (jpeg == null || jpeg.length == 0) continue;
                final Intent result = new Intent(ACTION_TASK_PREVIEW_RESULT);
                result.setPackage("com.moklas.moklisos");
                result.putExtra(EXTRA_TASK_ID, taskId);
                result.putExtra(EXTRA_JPEG, jpeg);
                mContext.sendBroadcast(result);
            }
        }, "MouklisOverviewTasks").start();
    }

    private Bitmap captureTaskSnapshotBitmap(final int taskId) throws Exception {
        final Class<?> atmClass = Class.forName("android.app.ActivityTaskManager");
        final Object service = atmClass.getMethod("getService").invoke(null);
        if (service == null) return null;

        Object snapshot = invokeSnapshotMethod(service, "takeTaskSnapshot", taskId);
        if (snapshot == null) snapshot = invokeSnapshotMethod(service, "getTaskSnapshot", taskId);
        if (snapshot == null) return null;

        final Method bufferMethod = snapshot.getClass().getMethod("getHardwareBuffer");
        final HardwareBuffer buffer = (HardwareBuffer) bufferMethod.invoke(snapshot);
        if (buffer == null) return null;
        try {
            ColorSpace colorSpace = null;
            try {
                colorSpace = (ColorSpace) snapshot.getClass().getMethod("getColorSpace").invoke(snapshot);
            } catch (Throwable ignored) { }
            final Bitmap hardware = Bitmap.wrapHardwareBuffer(buffer, colorSpace);
            if (hardware == null) return null;
            Bitmap software = hardware.copy(Bitmap.Config.ARGB_8888, false);
            if (software == null) return null;

            final float scale = Math.min(1f, Math.min(
                    (float) TASK_PREVIEW_MAX_WIDTH / Math.max(1, software.getWidth()),
                    (float) TASK_PREVIEW_MAX_HEIGHT / Math.max(1, software.getHeight())));
            if (scale < 1f) {
                final int width = Math.max(1, Math.round(software.getWidth() * scale));
                final int height = Math.max(1, Math.round(software.getHeight() * scale));
                final Bitmap scaled = Bitmap.createScaledBitmap(software, width, height, true);
                if (scaled != software) software.recycle();
                software = scaled;
            }
            return software;
        } finally {
            try { buffer.close(); } catch (Throwable ignored) { }
        }
    }

    private Object invokeSnapshotMethod(Object service, String name, int taskId) {
        Method best = null;
        for (Method method : service.getClass().getMethods()) {
            if (!name.equals(method.getName())) continue;
            final Class<?>[] params = method.getParameterTypes();
            if (params.length == 0 || params[0] != int.class) continue;
            if (best == null || params.length < best.getParameterTypes().length) best = method;
        }
        if (best == null) return null;
        try {
            final Class<?>[] params = best.getParameterTypes();
            final Object[] args = new Object[params.length];
            for (int i = 0; i < params.length; i++) {
                if (i == 0) args[i] = taskId;
                else if (params[i] == boolean.class) args[i] = false;
                else if (params[i] == int.class) args[i] = 0;
                else if (params[i] == long.class) args[i] = 0L;
                else args[i] = null;
            }
            best.setAccessible(true);
            return best.invoke(service, args);
        } catch (Throwable t) {
            return null;
        }
    }

    private void captureAndReply(final int desktopId) {
        if (desktopId <= 0) return;
        new Thread(() -> {
            byte[] jpeg = null;
            try {
                jpeg = captureDisplayJpeg();
            } catch (Throwable t) {
                Log.e(TAG, "Display capture failed", t);
            }

            final Intent result = new Intent(ACTION_CAPTURE_RESULT);
            result.setPackage("com.moklas.moklisos");
            result.putExtra(EXTRA_DESKTOP_ID, desktopId);
            if (jpeg != null && jpeg.length > 0) {
                result.putExtra(EXTRA_JPEG, jpeg);
                Log.d(TAG, "capture desktop=" + desktopId + " bytes=" + jpeg.length);
            } else {
                result.putExtra(EXTRA_JPEG, new byte[0]);
            }
            mContext.sendBroadcast(result);
        }, "MouklisOverviewCapture").start();
    }

    private byte[] captureDisplayJpeg() {
        final IBinder displayToken = SurfaceControl.getInternalDisplayToken();
        if (displayToken == null) return null;

        final DisplayMetrics dm = mContext.getResources().getDisplayMetrics();
        final int sourceW = Math.max(1, dm.widthPixels);
        final int sourceH = Math.max(1, dm.heightPixels);
        final float scale = Math.min(1f, Math.min(
                (float) CAPTURE_MAX_WIDTH / sourceW,
                (float) CAPTURE_MAX_HEIGHT / sourceH));
        final int targetW = Math.max(1, Math.round(sourceW * scale));
        final int targetH = Math.max(1, Math.round(sourceH * scale));

        final SurfaceControl.DisplayCaptureArgs args =
                new SurfaceControl.DisplayCaptureArgs.Builder(displayToken)
                        .setSize(targetW, targetH)
                        .build();
        final SurfaceControl.ScreenshotHardwareBuffer buffer = SurfaceControl.captureDisplay(args);
        if (buffer == null) return null;
        final Bitmap hardware = buffer.asBitmap();
        if (hardware == null) return null;

        Bitmap software = hardware.copy(Bitmap.Config.ARGB_8888, false);
        if (software == null) return null;
        if (software.getWidth() != targetW || software.getHeight() != targetH) {
            final Bitmap scaled = Bitmap.createScaledBitmap(software, targetW, targetH, true);
            if (scaled != software) software.recycle();
            software = scaled;
        }

        final ByteArrayOutputStream out = new ByteArrayOutputStream(128 * 1024);
        software.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out);
        software.recycle();
        return out.toByteArray();
    }
}
