/*
 * Copyright (C) 2015 The Android Open Source Project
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

package com.android.server.wm;

import static android.app.ActivityTaskManager.RESIZE_MODE_USER;
import static android.app.ActivityTaskManager.RESIZE_MODE_USER_FORCED;
import static android.os.InputConstants.DEFAULT_DISPATCHING_TIMEOUT_MILLIS;
import static android.os.Trace.TRACE_TAG_WINDOW_MANAGER;

import static com.android.internal.policy.TaskResizingAlgorithm.CTRL_BOTTOM;
import static com.android.internal.policy.TaskResizingAlgorithm.CTRL_LEFT;
import static com.android.internal.policy.TaskResizingAlgorithm.CTRL_NONE;
import static com.android.internal.policy.TaskResizingAlgorithm.CTRL_RIGHT;
import static com.android.internal.policy.TaskResizingAlgorithm.CTRL_TOP;
import static com.android.internal.protolog.ProtoLogGroup.WM_DEBUG_ORIENTATION;
import static com.android.server.wm.DragResizeMode.DRAG_RESIZE_MODE_FREEFORM;
import static com.android.server.wm.WindowManagerDebugConfig.DEBUG_TASK_POSITIONING;
import static com.android.server.wm.WindowManagerDebugConfig.TAG_WITH_CLASS_NAME;
import static com.android.server.wm.WindowManagerDebugConfig.TAG_WM;
import static com.android.server.wm.WindowManagerService.dipToPixel;
import static com.android.server.wm.WindowState.MINIMUM_VISIBLE_HEIGHT_IN_DP;
import static com.android.server.wm.WindowState.MINIMUM_VISIBLE_WIDTH_IN_DP;

import android.annotation.NonNull;
import android.content.Intent;
import android.graphics.Point;
import android.graphics.Rect;
import android.os.Binder;
import android.os.IBinder;
import android.os.InputConfig;
import android.os.RemoteException;
import android.os.SystemClock;
import android.os.Trace;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Slog;
import android.view.BatchedInputEventReceiver;
import android.view.InputApplicationHandle;
import android.view.InputChannel;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.InputEventReceiver;
import android.view.InputWindowHandle;
import android.view.MotionEvent;
import android.view.WindowManager;

import com.android.internal.annotations.VisibleForTesting;
import com.android.internal.policy.TaskResizingAlgorithm;
import com.android.internal.policy.TaskResizingAlgorithm.CtrlType;
import com.android.internal.protolog.common.ProtoLog;

class TaskPositioner implements IBinder.DeathRecipient {
    private static final boolean DEBUG_ORIENTATION_VIOLATIONS = false;
    private static final String TAG_LOCAL = "TaskPositioner";
    private static final String TAG = TAG_WITH_CLASS_NAME ? TAG_LOCAL : TAG_WM;
    private static final String MOUKLIS_WORK_AREA_SETTING = "mouklis_desktop_work_area";
    private static final String MOUKLIS_SNAP_ACTION_UI = "com.moklas.moklisos.snap.UI";
    private static final String MOUKLIS_LAUNCHER_PACKAGE = "com.moklas.moklisos";
    private static final String MOUKLIS_SNAP_MODE_DRAG = "drag";
    private static final String MOUKLIS_SNAP_ACTIVE_PREFIX = "mouklis_snap_active_task_";
    private static final String MOUKLIS_SNAP_RESTORE_PREFIX = "mouklis_snap_restore_task_";
    private static final long MOUKLIS_UNSNAP_ANIMATION_MS = 140L;

    private static Factory sFactory;

    public static final float RESIZING_HINT_ALPHA = 0.5f;

    public static final int RESIZING_HINT_DURATION_MS = 0;

    private final WindowManagerService mService;
    private InputEventReceiver mInputEventReceiver;
    private DisplayContent mDisplayContent;
    private Rect mTmpRect = new Rect();
    private int mMinVisibleWidth;
    private int mMinVisibleHeight;

    @VisibleForTesting
    Task mTask;
    WindowState mWindow;
    private boolean mResizing;
    private boolean mPreserveOrientation;
    private boolean mStartOrientationWasLandscape;
    private final Rect mWindowOriginalBounds = new Rect();
    private final Rect mWindowDragBounds = new Rect();
    private final Point mMaxVisibleSize = new Point();
    private float mStartDragX;
    private float mStartDragY;
    @CtrlType
    private int mCtrlType = CTRL_NONE;
    @VisibleForTesting
    boolean mDragEnded;
    IBinder mClientCallback;

    // MouklisOS Snap Layouts RC3: legacy DecorCaptionView drag path (system_server TaskPositioner).
    private boolean mMouklisSnapVisible;
    private int mMouklisSnapLayout = -1;
    private int mMouklisSnapZone = -1;
    private final Rect mMouklisSnapWork = new Rect();
    private final Rect mMouklisSnapBar = new Rect();
    private final Rect mMouklisSnapPreview = new Rect();
    private final Rect mMouklisUnsnapFrom = new Rect();
    private final Rect mMouklisUnsnapTo = new Rect();
    private boolean mMouklisUnsnapAnimating;
    private long mMouklisUnsnapAnimationStart;

    InputChannel mClientChannel;
    InputApplicationHandle mDragApplicationHandle;
    InputWindowHandle mDragWindowHandle;

    /** Use {@link #create(WindowManagerService)} instead. */
    @VisibleForTesting
    TaskPositioner(WindowManagerService service) {
        mService = service;
    }

    private boolean onInputEvent(InputEvent event) {
        // All returns need to be in the try block to make sure the finishInputEvent is
        // called correctly.
        if (!(event instanceof MotionEvent)
                || (event.getSource() & InputDevice.SOURCE_CLASS_POINTER) == 0) {
            return false;
        }
        final MotionEvent motionEvent = (MotionEvent) event;
        if (mDragEnded) {
            // The drag has ended but the clean-up message has not been processed by
            // window manager. Drop events that occur after this until window manager
            // has a chance to clean-up the input handle.
            return true;
        }

        final float newX = motionEvent.getRawX();
        final float newY = motionEvent.getRawY();

        switch (motionEvent.getAction()) {
            case MotionEvent.ACTION_DOWN: {
                if (DEBUG_TASK_POSITIONING) {
                    Slog.w(TAG, "ACTION_DOWN @ {" + newX + ", " + newY + "}");
                }
            }
            break;

            case MotionEvent.ACTION_MOVE: {
                if (DEBUG_TASK_POSITIONING) {
                    Slog.w(TAG, "ACTION_MOVE @ {" + newX + ", " + newY + "}");
                }
                synchronized (mService.mGlobalLock) {
                    mDragEnded = notifyMoveLocked(newX, newY);
                    mTask.getDimBounds(mTmpRect);
                }
                if (!mTmpRect.equals(mWindowDragBounds)) {
                    Trace.traceBegin(TRACE_TAG_WINDOW_MANAGER,
                            "wm.TaskPositioner.resizeTask");
                    resizeTask(RESIZE_MODE_USER);
                    Trace.traceEnd(Trace.TRACE_TAG_WINDOW_MANAGER);
                }
                if (mCtrlType == CTRL_NONE) {
                    updateMouklisSnapDrag(newX, newY);
                }
            }
            break;

            case MotionEvent.ACTION_UP: {
                if (DEBUG_TASK_POSITIONING) {
                    Slog.w(TAG, "ACTION_UP @ {" + newX + ", " + newY + "}");
                }
                boolean snapApplied = false;
                if (mCtrlType == CTRL_NONE && mMouklisSnapVisible) {
                    synchronized (mService.mGlobalLock) {
                        snapApplied = applyMouklisSnapOnRelease(newX, newY);
                    }
                    if (snapApplied) {
                        resizeTask(RESIZE_MODE_USER_FORCED);
                    }
                }
                resetMouklisSnapState(true);
                mDragEnded = true;
            }
            break;

            case MotionEvent.ACTION_CANCEL: {
                if (DEBUG_TASK_POSITIONING) {
                    Slog.w(TAG, "ACTION_CANCEL @ {" + newX + ", " + newY + "}");
                }
                resetMouklisSnapState(true);
                mDragEnded = true;
            }
            break;
        }

        if (mDragEnded) {
            final boolean wasResizing = mResizing;
            synchronized (mService.mGlobalLock) {
                endDragLocked();
                mTask.getDimBounds(mTmpRect);
            }
            if (wasResizing && !mTmpRect.equals(mWindowDragBounds)) {
                // We were using fullscreen surface during resizing. Request
                // resizeTask() one last time to restore surface to window size.
                resizeTask(RESIZE_MODE_USER_FORCED);
            }

            // Post back to WM to handle clean-ups. We still need the input
            // event handler for the last finishInputEvent()!
            mService.mTaskPositioningController.finishTaskPositioning();
        }
        return true;
    }

    @VisibleForTesting
    Rect getWindowDragBounds() {
        return mWindowDragBounds;
    }

    /**
     * @param displayContent The Display that the window being dragged is on.
     * @param win The window which will be dragged.
     */
    void register(DisplayContent displayContent, @NonNull WindowState win) {
        if (DEBUG_TASK_POSITIONING) {
            Slog.d(TAG, "Registering task positioner");
        }

        if (mClientChannel != null) {
            Slog.e(TAG, "Task positioner already registered");
            return;
        }

        mDisplayContent = displayContent;
        mClientChannel = mService.mInputManager.createInputChannel(TAG);

        mInputEventReceiver = new BatchedInputEventReceiver.SimpleBatchedInputEventReceiver(
                mClientChannel, mService.mAnimationHandler.getLooper(),
                mService.mAnimator.getChoreographer(), this::onInputEvent);

        mDragApplicationHandle = new InputApplicationHandle(new Binder(), TAG,
                DEFAULT_DISPATCHING_TIMEOUT_MILLIS);

        mDragWindowHandle = new InputWindowHandle(mDragApplicationHandle,
                displayContent.getDisplayId());
        mDragWindowHandle.name = TAG;
        mDragWindowHandle.token = mClientChannel.getToken();
        mDragWindowHandle.layoutParamsType = WindowManager.LayoutParams.TYPE_DRAG;
        mDragWindowHandle.dispatchingTimeoutMillis = DEFAULT_DISPATCHING_TIMEOUT_MILLIS;
        mDragWindowHandle.ownerPid = WindowManagerService.MY_PID;
        mDragWindowHandle.ownerUid = WindowManagerService.MY_UID;
        mDragWindowHandle.scaleFactor = 1.0f;
        // When dragging the window around, we do not want to steal focus for the window.
        mDragWindowHandle.inputConfig = InputConfig.NOT_FOCUSABLE;

        // The drag window cannot receive new touches.
        mDragWindowHandle.touchableRegion.setEmpty();

        // Pause rotations before a drag.
        ProtoLog.d(WM_DEBUG_ORIENTATION, "Pausing rotation during re-position");
        mDisplayContent.getDisplayRotation().pause();

        // Notify InputMonitor to take mDragWindowHandle.
        mService.mTaskPositioningController.showInputSurface(win.getDisplayId());

        final Rect displayBounds = mTmpRect;
        displayContent.getBounds(displayBounds);
        final DisplayMetrics displayMetrics = displayContent.getDisplayMetrics();
        mMinVisibleWidth = dipToPixel(MINIMUM_VISIBLE_WIDTH_IN_DP, displayMetrics);
        mMinVisibleHeight = dipToPixel(MINIMUM_VISIBLE_HEIGHT_IN_DP, displayMetrics);
        mMaxVisibleSize.set(displayBounds.width(), displayBounds.height());

        mDragEnded = false;

        try {
            mClientCallback = win.mClient.asBinder();
            mClientCallback.linkToDeath(this, 0 /* flags */);
        } catch (RemoteException e) {
            // The caller has died, so clean up TaskPositioningController.
            mService.mTaskPositioningController.finishTaskPositioning();
            return;
        }
        mWindow = win;
        mTask = win.getTask();
    }

    void unregister() {
        if (DEBUG_TASK_POSITIONING) {
            Slog.d(TAG, "Unregistering task positioner");
        }

        if (mClientChannel == null) {
            Slog.e(TAG, "Task positioner not registered");
            return;
        }

        mService.mTaskPositioningController.hideInputSurface(mDisplayContent.getDisplayId());
        mService.mInputManager.removeInputChannel(mClientChannel.getToken());

        mInputEventReceiver.dispose();
        mInputEventReceiver = null;
        mClientChannel.dispose();
        mClientChannel = null;

        mDragWindowHandle = null;
        mDragApplicationHandle = null;
        mDragEnded = true;

        // Notify InputMonitor to remove mDragWindowHandle.
        mDisplayContent.getInputMonitor().updateInputWindowsLw(true /*force*/);

        // Resume rotations after a drag.
        ProtoLog.d(WM_DEBUG_ORIENTATION, "Resuming rotation after re-position");
        mDisplayContent.getDisplayRotation().resume();
        mDisplayContent = null;
        if (mClientCallback != null) {
            mClientCallback.unlinkToDeath(this, 0 /* flags */);
        }
        mWindow = null;
    }

    /**
     * Starts moving or resizing the task. This method should be only called from
     * {@link TaskPositioningController#startPositioningLocked} or unit tests.
     */
    void startDrag(boolean resize, boolean preserveOrientation, float startX, float startY) {
        if (DEBUG_TASK_POSITIONING) {
            Slog.d(TAG, "startDrag: win=" + mWindow + ", resize=" + resize
                    + ", preserveOrientation=" + preserveOrientation + ", {" + startX + ", "
                    + startY + "}");
        }
        // Clear a stale chooser from any previous drag before starting a new legacy-caption move.
        resetMouklisSnapState(true);
        mMouklisUnsnapAnimating = false;
        mMouklisUnsnapFrom.setEmpty();
        mMouklisUnsnapTo.setEmpty();

        // Use the bounds of the task which accounts for
        // multiple app windows. Don't use any bounds from win itself as it
        // may not be the same size as the task.
        final Rect startBounds = mTmpRect;
        mTask.getBounds(startBounds);

        mCtrlType = CTRL_NONE;
        mStartDragX = startX;
        mStartDragY = startY;
        mPreserveOrientation = preserveOrientation;

        if (resize) {
            // MouklisOS Freeform Resize Grip RC1: Android's legacy TaskPositioner normally infers
            // resize direction only when ACTION_DOWN is outside task bounds. Our emergency grip is
            // deliberately inside the bottom-right corner, so explicitly map it to RIGHT|BOTTOM.
            if (mDisplayContent != null
                    && mDisplayContent.isMouklisResizeRecoveryGrip(
                            mTask, Math.round(startX), Math.round(startY))) {
                mCtrlType = CTRL_RIGHT | CTRL_BOTTOM;
            } else {
                if (startX < startBounds.left) {
                    mCtrlType |= CTRL_LEFT;
                }
                if (startX > startBounds.right) {
                    mCtrlType |= CTRL_RIGHT;
                }
                if (startY < startBounds.top) {
                    mCtrlType |= CTRL_TOP;
                }
                if (startY > startBounds.bottom) {
                    mCtrlType |= CTRL_BOTTOM;
                }
            }
            mResizing = mCtrlType != CTRL_NONE;
        }

        // In case of !isDockedInEffect we are using the union of all task bounds. These might be
        // made up out of multiple windows which are only partially overlapping. When that happens,
        // the orientation from the window of interest to the entire stack might diverge. However
        // for now we treat them as the same.
        mStartOrientationWasLandscape = startBounds.width() >= startBounds.height();
        mWindowOriginalBounds.set(startBounds);
        if (!resize) {
            prepareMouklisUnsnapIfNeeded(startBounds, startX, startY);
        }

        // Notify the app that resizing has started, even though we haven't received any new
        // bounds yet. This will guarantee that the app starts the backdrop renderer before
        // configuration changes which could cause an activity restart.
        if (mResizing) {
            notifyMoveLocked(startX, startY);

            // The WindowPositionerEventReceiver callbacks are delivered on the same handler so this
            // initial resize is always guaranteed to happen before subsequent drag resizes.
            mService.mH.post(() -> resizeTask(RESIZE_MODE_USER_FORCED));
        }

        // Make sure we always have valid drag bounds even if the drag ends before any move events
        // have been handled.
        mWindowDragBounds.set(startBounds);
    }

    private void endDragLocked() {
        mResizing = false;
        mMouklisUnsnapAnimating = false;
        mMouklisUnsnapFrom.setEmpty();
        mMouklisUnsnapTo.setEmpty();
        mTask.setDragResizing(false, DRAG_RESIZE_MODE_FREEFORM);
    }

    /** Returns true if the move operation should be ended. */
    @VisibleForTesting
    boolean notifyMoveLocked(float x, float y) {
        if (DEBUG_TASK_POSITIONING) {
            Slog.d(TAG, "notifyMoveLocked: {" + x + "," + y + "}");
        }

        if (mCtrlType != CTRL_NONE) {
            resizeDrag(x, y);
            mTask.setDragResizing(true, DRAG_RESIZE_MODE_FREEFORM);
            return false;
        }

        // This is a moving or scrolling operation.
        updateMouklisUnsnapAnimation();

        // Only allow to move in stable area so the target window won't be covered by system bar.
        // Though {@link Task#resolveOverrideConfiguration} should also avoid the case.
        getMouklisWorkArea(mTmpRect);
        // The task may be put in a limited display area.
        mTmpRect.intersect(mTask.getRootTask().getParent().getBounds());

        int nX = (int) x;
        int nY = (int) y;
        if (!mTmpRect.contains(nX, nY)) {
            // For a moving operation we allow the pointer to go out of the stack bounds, but
            // use the clamped pointer position for the drag bounds computation.
            nX = Math.min(Math.max(nX, mTmpRect.left), mTmpRect.right);
            nY = Math.min(Math.max(nY, mTmpRect.top), mTmpRect.bottom);
        }

        updateWindowDragBounds(nX, nY, mTmpRect);
        return false;
    }

    /**
     * The user is drag - resizing the window.
     *
     * @param x The x coordinate of the current drag coordinate.
     * @param y the y coordinate of the current drag coordinate.
     */
    @VisibleForTesting
    void resizeDrag(float x, float y) {
        updateDraggedBounds(TaskResizingAlgorithm.resizeDrag(x, y, mStartDragX, mStartDragY,
                mWindowOriginalBounds, mCtrlType, mMinVisibleWidth, mMinVisibleHeight,
                mMaxVisibleSize, mPreserveOrientation, mStartOrientationWasLandscape));

        // MouklisOS hard wall for drag-resize: top/bottom edges stop at the dynamic bars.
        getMouklisWorkArea(mTmpRect);
        mTmpRect.intersect(mTask.getRootTask().getParent().getBounds());
        if ((mCtrlType & CTRL_TOP) != 0 && mWindowDragBounds.top < mTmpRect.top) {
            mWindowDragBounds.top = mTmpRect.top;
        }
        if ((mCtrlType & CTRL_BOTTOM) != 0 && mWindowDragBounds.bottom > mTmpRect.bottom) {
            mWindowDragBounds.bottom = mTmpRect.bottom;
        }

        // The hard-wall clamp runs after TaskResizingAlgorithm, so it must not accidentally
        // shrink a window below Android's own minimum visible height. Preserve the anchored
        // opposite edge whenever the work area has enough room; if it does not, the work-area
        // wall remains authoritative rather than allowing the task behind a Mouklis bar.
        if (mWindowDragBounds.height() < mMinVisibleHeight) {
            if ((mCtrlType & CTRL_TOP) != 0 && (mCtrlType & CTRL_BOTTOM) == 0) {
                mWindowDragBounds.top = Math.max(
                        mTmpRect.top, mWindowDragBounds.bottom - mMinVisibleHeight);
            } else if ((mCtrlType & CTRL_BOTTOM) != 0 && (mCtrlType & CTRL_TOP) == 0) {
                mWindowDragBounds.bottom = Math.min(
                        mTmpRect.bottom, mWindowDragBounds.top + mMinVisibleHeight);
            }
        }
    }

    private void updateDraggedBounds(Rect newBounds) {
        mWindowDragBounds.set(newBounds);

        checkBoundsForOrientationViolations(mWindowDragBounds);
    }

    /**
     * Validate bounds against orientation violations (if DEBUG_ORIENTATION_VIOLATIONS is set).
     *
     * @param bounds The bounds to be checked.
     */
    private void checkBoundsForOrientationViolations(Rect bounds) {
        // When using debug check that we are not violating the given constraints.
        if (DEBUG_ORIENTATION_VIOLATIONS) {
            if (mStartOrientationWasLandscape != (bounds.width() >= bounds.height())) {
                Slog.e(TAG, "Orientation violation detected! should be "
                        + (mStartOrientationWasLandscape ? "landscape" : "portrait")
                        + " but is the other");
            } else {
                Slog.v(TAG, "new bounds size: " + bounds.width() + " x " + bounds.height());
            }
            if (mMinVisibleWidth > bounds.width() || mMinVisibleHeight > bounds.height()) {
                Slog.v(TAG, "Minimum requirement violated: Width(min, is)=(" + mMinVisibleWidth
                        + ", " + bounds.width() + ") Height(min,is)=("
                        + mMinVisibleHeight + ", " + bounds.height() + ")");
            }
            if (mMaxVisibleSize.x < bounds.width() || mMaxVisibleSize.y < bounds.height()) {
                Slog.v(TAG, "Maximum requirement violated: Width(min, is)=(" + mMaxVisibleSize.x
                        + ", " + bounds.width() + ") Height(min,is)=("
                        + mMaxVisibleSize.y + ", " + bounds.height() + ")");
            }
        }
    }

    private void updateMouklisSnapDrag(float x, float y) {
        getMouklisWorkArea(mMouklisSnapWork);
        mMouklisSnapWork.intersect(mTask.getRootTask().getParent().getBounds());
        if (mMouklisSnapWork.isEmpty()) {
            resetMouklisSnapState(true);
            return;
        }

        buildMouklisSnapBar(mMouklisSnapWork, mMouklisSnapBar);
        final int activationBand = mouklisDp(30f);
        final int exitBand = mouklisDp(38f);
        final boolean shouldEnter = y <= mMouklisSnapWork.top + activationBand;
        final boolean shouldStay = mMouklisSnapVisible && y <= mMouklisSnapBar.bottom + exitBand;
        if (!shouldEnter && !shouldStay) {
            resetMouklisSnapState(true);
            return;
        }

        final int[] hit = mouklisSnapHit(mMouklisSnapBar, x, y);
        final int layout = hit != null ? hit[0] : -1;
        final int zone = hit != null ? hit[1] : -1;
        if (mMouklisSnapVisible && mMouklisSnapLayout == layout && mMouklisSnapZone == zone) {
            return;
        }

        mMouklisSnapVisible = true;
        mMouklisSnapLayout = layout;
        mMouklisSnapZone = zone;
        mMouklisSnapPreview.setEmpty();
        if (hit != null) {
            final Rect preview = mouklisSnapTargetRect(
                    mMouklisSnapWork, layout, zone, mouklisDp(6f));
            if (preview != null) mMouklisSnapPreview.set(preview);
        }
        sendMouklisSnapUi(true, layout, zone, mMouklisSnapBar,
                mMouklisSnapWork, mMouklisSnapPreview);
    }

    private boolean applyMouklisSnapOnRelease(float x, float y) {
        if (!mMouklisSnapVisible || mMouklisSnapWork.isEmpty() || mMouklisSnapBar.isEmpty()) {
            return false;
        }
        final int[] hit = mouklisSnapHit(mMouklisSnapBar, x, y);
        if (hit == null) return false;
        final Rect target = mouklisSnapTargetRect(
                mMouklisSnapWork, hit[0], hit[1], mouklisDp(6f));
        if (target == null || target.isEmpty()) return false;
        writeMouklisPersistentSnapState(mWindowOriginalBounds);
        mWindowDragBounds.set(target);
        return true;
    }

    private String mouklisSnapActiveKey() {
        return MOUKLIS_SNAP_ACTIVE_PREFIX + (mTask != null ? mTask.mTaskId : -1);
    }

    private String mouklisSnapRestoreKey() {
        return MOUKLIS_SNAP_RESTORE_PREFIX + (mTask != null ? mTask.mTaskId : -1);
    }

    private Rect readMouklisPersistentRestoreBounds() {
        if (mTask == null) return null;
        final String raw = Settings.Global.getString(
                mService.mContext.getContentResolver(), mouklisSnapRestoreKey());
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

    private boolean isMouklisPersistentlySnapped() {
        return mTask != null && Settings.Global.getInt(
                mService.mContext.getContentResolver(), mouklisSnapActiveKey(), 0) == 1;
    }

    private void writeMouklisPersistentSnapState(Rect restoreBounds) {
        if (mTask == null || restoreBounds == null || restoreBounds.isEmpty()) return;
        if (Settings.Global.getString(
                mService.mContext.getContentResolver(), mouklisSnapRestoreKey()) == null) {
            Settings.Global.putString(
                    mService.mContext.getContentResolver(),
                    mouklisSnapRestoreKey(),
                    restoreBounds.left + "," + restoreBounds.top + ","
                            + restoreBounds.right + "," + restoreBounds.bottom);
        }
        Settings.Global.putInt(
                mService.mContext.getContentResolver(), mouklisSnapActiveKey(), 1);
    }

    private void clearMouklisPersistentSnapState() {
        if (mTask == null) return;
        Settings.Global.putInt(
                mService.mContext.getContentResolver(), mouklisSnapActiveKey(), 0);
        Settings.Global.putString(
                mService.mContext.getContentResolver(), mouklisSnapRestoreKey(), null);
    }

    private void prepareMouklisUnsnapIfNeeded(Rect currentBounds, float pointerX, float pointerY) {
        if (!isMouklisPersistentlySnapped()) return;
        final Rect stored = readMouklisPersistentRestoreBounds();
        if (stored == null || stored.isEmpty() || currentBounds == null || currentBounds.isEmpty()) {
            clearMouklisPersistentSnapState();
            return;
        }

        final Rect work = new Rect();
        getMouklisWorkArea(work);
        if (mTask != null && mTask.getRootTask() != null && mTask.getRootTask().getParent() != null) {
            work.intersect(mTask.getRootTask().getParent().getBounds());
        }
        if (work.isEmpty()) return;

        final float ratioX = Math.max(0f, Math.min(1f,
                (pointerX - currentBounds.left) / Math.max(1f, currentBounds.width())));
        final float ratioY = Math.max(0f, Math.min(1f,
                (pointerY - currentBounds.top) / Math.max(1f, currentBounds.height())));

        int left = Math.round(pointerX - stored.width() * ratioX);
        int top = Math.round(pointerY - stored.height() * ratioY);
        if (stored.width() <= work.width()) {
            left = Math.max(work.left, Math.min(left, work.right - stored.width()));
        } else {
            left = work.left;
        }
        if (stored.height() <= work.height()) {
            top = Math.max(work.top, Math.min(top, work.bottom - stored.height()));
        } else {
            top = work.top;
        }

        mMouklisUnsnapFrom.set(currentBounds);
        mMouklisUnsnapTo.set(stored);
        mMouklisUnsnapTo.offsetTo(left, top);
        mMouklisUnsnapAnimating = true;
        mMouklisUnsnapAnimationStart = SystemClock.uptimeMillis();
        clearMouklisPersistentSnapState();
    }

    private void updateMouklisUnsnapAnimation() {
        if (!mMouklisUnsnapAnimating) return;
        final float raw = Math.min(1f,
                (SystemClock.uptimeMillis() - mMouklisUnsnapAnimationStart)
                        / (float) MOUKLIS_UNSNAP_ANIMATION_MS);
        final float eased = 1f - (1f - raw) * (1f - raw) * (1f - raw);
        mWindowOriginalBounds.set(
                Math.round(mMouklisUnsnapFrom.left
                        + (mMouklisUnsnapTo.left - mMouklisUnsnapFrom.left) * eased),
                Math.round(mMouklisUnsnapFrom.top
                        + (mMouklisUnsnapTo.top - mMouklisUnsnapFrom.top) * eased),
                Math.round(mMouklisUnsnapFrom.right
                        + (mMouklisUnsnapTo.right - mMouklisUnsnapFrom.right) * eased),
                Math.round(mMouklisUnsnapFrom.bottom
                        + (mMouklisUnsnapTo.bottom - mMouklisUnsnapFrom.bottom) * eased));
        if (raw >= 1f) {
            mMouklisUnsnapAnimating = false;
            mWindowOriginalBounds.set(mMouklisUnsnapTo);
        }
    }

    private void resetMouklisSnapState(boolean notifyLauncher) {
        final boolean wasVisible = mMouklisSnapVisible;
        mMouklisSnapVisible = false;
        mMouklisSnapLayout = -1;
        mMouklisSnapZone = -1;
        mMouklisSnapWork.setEmpty();
        mMouklisSnapBar.setEmpty();
        mMouklisSnapPreview.setEmpty();
        if (notifyLauncher && wasVisible) {
            final Intent intent = new Intent(MOUKLIS_SNAP_ACTION_UI)
                    .setPackage(MOUKLIS_LAUNCHER_PACKAGE)
                    .putExtra("visible", false);
            mService.mContext.sendBroadcast(intent);
        }
    }

    private void sendMouklisSnapUi(boolean visible, int layout, int zone, Rect bar,
            Rect work, Rect preview) {
        final Intent intent = new Intent(MOUKLIS_SNAP_ACTION_UI)
                .setPackage(MOUKLIS_LAUNCHER_PACKAGE)
                .putExtra("visible", visible)
                .putExtra("mode", MOUKLIS_SNAP_MODE_DRAG)
                .putExtra("taskId", mTask != null ? mTask.mTaskId : -1)
                .putExtra("layout", layout)
                .putExtra("zone", zone)
                .putExtra("anchorX", 0)
                .putExtra("anchorY", 0)
                .putExtra("barLeft", bar.left)
                .putExtra("barTop", bar.top)
                .putExtra("barRight", bar.right)
                .putExtra("barBottom", bar.bottom)
                .putExtra("workLeft", work.left)
                .putExtra("workTop", work.top)
                .putExtra("workRight", work.right)
                .putExtra("workBottom", work.bottom)
                .putExtra("previewLeft", preview.left)
                .putExtra("previewTop", preview.top)
                .putExtra("previewRight", preview.right)
                .putExtra("previewBottom", preview.bottom);
        mService.mContext.sendBroadcast(intent);
    }

    private void buildMouklisSnapBar(Rect work, Rect outBar) {
        final int margin = mouklisDp(12f);
        final int available = Math.max(1, work.width() - margin * 2);
        final int barWidth = Math.min(mouklisDp(760f), available);
        final int barHeight = mouklisDp(72f);
        final int left = work.left + (work.width() - barWidth) / 2;
        final int top = work.top + mouklisDp(8f);
        outBar.set(left, top, left + barWidth, top + barHeight);
    }

    private int[] mouklisSnapHit(Rect bar, float x, float y) {
        if (bar == null || bar.isEmpty() || !bar.contains((int) x, (int) y)) return null;
        final int padding = Math.max(1, Math.round(bar.height() * 0.11f));
        final int gap = padding;
        final int contentWidth = bar.width() - padding * 2 - gap * 5;
        if (contentWidth <= 0) return null;
        final float tileWidth = contentWidth / 6f;
        final float tileHeight = Math.max(1f, bar.height() - padding * 2f);
        final float localX = x - bar.left - padding;
        final float localY = y - bar.top - padding;
        if (localX < 0f || localY < 0f || localY > tileHeight) return null;

        for (int layout = 0; layout < 6; layout++) {
            final float tileLeft = layout * (tileWidth + gap);
            final float tileRight = tileLeft + tileWidth;
            if (localX >= tileLeft && localX <= tileRight) {
                final float nx = mouklisClamp01((localX - tileLeft) / Math.max(1f, tileWidth));
                final float ny = mouklisClamp01(localY / tileHeight);
                return new int[] { layout, mouklisZoneFor(layout, nx, ny) };
            }
        }
        return null;
    }

    private int mouklisZoneFor(int layout, float x, float y) {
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

    private Rect mouklisSnapTargetRect(Rect work, int layout, int zone, int gap) {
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

    private int mouklisDp(float value) {
        final float density = Math.max(1f,
                mService.mContext.getResources().getDisplayMetrics().density);
        return Math.max(1, Math.round(value * density));
    }

    private static float mouklisClamp01(float value) {
        return Math.max(0f, Math.min(1f, value));
    }

    private void getMouklisWorkArea(Rect outBounds) {
        // Start from Android's ordinary stable area as a safe fallback.
        mDisplayContent.getStableRect(outBounds);

        final String raw = Settings.Global.getString(
                mService.mContext.getContentResolver(), MOUKLIS_WORK_AREA_SETTING);
        if (raw == null) return;

        final String[] parts = raw.split(",", -1);
        if (parts.length != 2) return;

        try {
            final int top = Integer.parseInt(parts[0].trim());
            final int bottom = Integer.parseInt(parts[1].trim());
            if (top < 0 || bottom < 0 || top > 4096 || bottom > 4096) return;

            final Rect displayBounds = mDisplayContent.getBounds();
            if (top + bottom >= displayBounds.height()) return;

            outBounds.top = displayBounds.top + top;
            outBounds.bottom = displayBounds.bottom - bottom;
        } catch (NumberFormatException ignored) {
        }
    }

    private void updateWindowDragBounds(int x, int y, Rect rootTaskBounds) {
        final int offsetX = Math.round(x - mStartDragX);
        final int offsetY = Math.round(y - mStartDragY);
        mWindowDragBounds.set(mWindowOriginalBounds);
        // Horizontally, at least mMinVisibleWidth pixels of the window should remain visible.
        final int maxLeft = rootTaskBounds.right - mMinVisibleWidth;
        final int minLeft = rootTaskBounds.left + mMinVisibleWidth - mWindowOriginalBounds.width();

        // MouklisOS vertical hard wall: the entire window stays between Top Bar and Taskbar.
        final int minTop = rootTaskBounds.top;
        final int maxTop = Math.max(minTop,
                rootTaskBounds.bottom - mWindowOriginalBounds.height());

        mWindowDragBounds.offsetTo(
                Math.min(Math.max(mWindowOriginalBounds.left + offsetX, minLeft), maxLeft),
                Math.min(Math.max(mWindowOriginalBounds.top + offsetY, minTop), maxTop));

        if (DEBUG_TASK_POSITIONING) Slog.d(TAG,
                "updateWindowDragBounds: " + mWindowDragBounds);
    }

    private void resizeTask(int reason) {
    // Mouklis OS: Deferred Resizing (Phantom Frame)
    // منع التحديث اللحظي فقط أثناء 'تغيير الحجم' لتفادي التشوه، مع السماح لـ 'التحريك' بالعمل بشكل طبيعي
    if (mResizing && reason == android.app.ActivityTaskManager.RESIZE_MODE_USER) {
        return;
    }
    
    try {
        mService.mAtmService.resizeTask(mTask.mTaskId, mWindowDragBounds, reason);
    } catch (IllegalArgumentException i) {
        String msg = i.getMessage();
        msg = msg == null ? "(null)" : msg;
        android.util.Slog.e(TAG, "cannot resize task: " + msg);
    }
}



    public String toShortString() {
        return TAG;
    }

    static void setFactory(Factory factory) {
        sFactory = factory;
    }

    static TaskPositioner create(WindowManagerService service) {
        if (sFactory == null) {
            sFactory = new Factory() {};
        }

        return sFactory.create(service);
    }

    @Override
    public void binderDied() {
        mService.mTaskPositioningController.finishTaskPositioning();
    }

    interface Factory {
        default TaskPositioner create(WindowManagerService service) {
            return new TaskPositioner(service);
        }
    }
}
