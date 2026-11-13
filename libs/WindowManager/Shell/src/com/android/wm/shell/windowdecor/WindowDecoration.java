/*
 * Copyright (C) 2022 The Android Open Source Project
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

package com.android.wm.shell.windowdecor;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.ActivityManager.RunningTaskInfo;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.PointF;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.ArrayMap;
import android.util.Slog;
import android.util.SparseArray;
import android.view.Display;
import android.view.InsetsState;
import android.view.LayoutInflater;
import android.view.SurfaceControl;
import android.view.SurfaceControlViewHost;
import android.view.View;
import android.view.ViewRootImpl;
import android.view.WindowManager;
import android.view.WindowlessWindowManager;
import android.view.animation.PathInterpolator;
import android.window.TaskConstants;
import android.window.WindowContainerToken;
import android.window.WindowContainerTransaction;

import com.android.wm.shell.ShellTaskOrganizer;
import com.android.wm.shell.common.DisplayController;

import java.util.function.Supplier;

/**
 * Manages a container surface and a windowless window to show window decoration. Responsible to
 * update window decoration window state and layout parameters on task info changes and so that
 * window decoration is in correct state and bounds.
 *
 * The container surface is a child of the task display area in the same display, so that window
 * decorations can be drawn out of the task bounds and receive input events from out of the task
 * bounds to support drag resizing.
 *
 * The windowless window that hosts window decoration is positioned in front of all activities, to
 * allow the foreground activity to draw its own background behind window decorations, such as
 * the window captions.
 *
 * @param <T> The type of the root view
 */
public abstract class WindowDecoration<T extends View & TaskFocusStateConsumer>
        implements AutoCloseable {
    private static final int[] CAPTION_INSETS_TYPES = { InsetsState.ITYPE_CAPTION_BAR };

    /**
     * System-wide context. Only used to create context with overridden configurations.
     */
    final Context mContext;
    final DisplayController mDisplayController;
    final ShellTaskOrganizer mTaskOrganizer;
    final Supplier<SurfaceControl.Builder> mSurfaceControlBuilderSupplier;
    final Supplier<SurfaceControl.Transaction> mSurfaceControlTransactionSupplier;
    final Supplier<WindowContainerTransaction> mWindowContainerTransactionSupplier;
    final SurfaceControlViewHostFactory mSurfaceControlViewHostFactory;
    private final DisplayController.OnDisplaysChangedListener mOnDisplaysChangedListener =
            new DisplayController.OnDisplaysChangedListener() {
                @Override
                public void onDisplayAdded(int displayId) {
                    if (mTaskInfo.displayId != displayId) {
                        return;
                    }

                    mDisplayController.removeDisplayWindowListener(this);
                    relayout(mTaskInfo);
                }
            };

    RunningTaskInfo mTaskInfo;
    final SurfaceControl mTaskSurface;

    Display mDisplay;
    Context mDecorWindowContext;
    SurfaceControl mDecorationContainerSurface;
    SurfaceControl mTaskBackgroundSurface;

    SurfaceControl mCaptionContainerSurface;
    private WindowlessWindowManager mCaptionWindowManager;
    private SurfaceControlViewHost mViewHost;

    private final Rect mCaptionInsetsRect = new Rect();
    private final Rect mTaskSurfaceCrop = new Rect();
    private final float[] mTmpColor = new float[3];

    WindowDecoration(
            Context context,
            DisplayController displayController,
            ShellTaskOrganizer taskOrganizer,
            RunningTaskInfo taskInfo,
            SurfaceControl taskSurface) {
        this(context, displayController, taskOrganizer, taskInfo, taskSurface,
                SurfaceControl.Builder::new, SurfaceControl.Transaction::new,
                WindowContainerTransaction::new, new SurfaceControlViewHostFactory() {});
    }

    WindowDecoration(
            Context context,
            DisplayController displayController,
            ShellTaskOrganizer taskOrganizer,
            RunningTaskInfo taskInfo,
            SurfaceControl taskSurface,
            Supplier<SurfaceControl.Builder> surfaceControlBuilderSupplier,
            Supplier<SurfaceControl.Transaction> surfaceControlTransactionSupplier,
            Supplier<WindowContainerTransaction> windowContainerTransactionSupplier,
            SurfaceControlViewHostFactory surfaceControlViewHostFactory) {
        mContext = context;
        mDisplayController = displayController;
        mTaskOrganizer = taskOrganizer;
        mTaskInfo = taskInfo;
        mTaskSurface = taskSurface;
        mSurfaceControlBuilderSupplier = surfaceControlBuilderSupplier;
        mSurfaceControlTransactionSupplier = surfaceControlTransactionSupplier;
        mWindowContainerTransactionSupplier = windowContainerTransactionSupplier;
        mSurfaceControlViewHostFactory = surfaceControlViewHostFactory;

        mDisplay = mDisplayController.getDisplay(mTaskInfo.displayId);
        mDecorWindowContext = mContext.createConfigurationContext(
                getConfigurationWithOverrides(mTaskInfo));

        // MouklisOS RC3: keep a live registry of the actual task SurfaceControl.  The registry is
        // shared by Caption and DesktopMode decorations, so minimize/restore does not depend on
        // which decoration implementation Bliss selected for a particular window.
        MouklisTaskMotionController.register(this);
    }

    /**
     * Get {@link Configuration} from supplied {@link RunningTaskInfo}.
     *
     * Allows values to be overridden before returning the configuration.
     */
    protected Configuration getConfigurationWithOverrides(RunningTaskInfo taskInfo) {
        return taskInfo.getConfiguration();
    }

    /**
     * Used by {@link WindowDecoration} to trigger a new relayout because the requirements for a
     * relayout weren't satisfied are satisfied now.
     *
     * @param taskInfo The previous {@link RunningTaskInfo} passed into {@link #relayout} or the
     *                 constructor.
     */
    abstract void relayout(RunningTaskInfo taskInfo);

    void relayout(RelayoutParams params, SurfaceControl.Transaction startT,
            SurfaceControl.Transaction finishT, WindowContainerTransaction wct, T rootView,
            RelayoutResult<T> outResult) {
        outResult.reset();

        final Configuration oldTaskConfig = mTaskInfo.getConfiguration();
        if (params.mRunningTaskInfo != null) {
            mTaskInfo = params.mRunningTaskInfo;
        }
        MouklisTaskMotionController.update(this);

        if (!mTaskInfo.isVisible) {
            releaseViews();
            finishT.hide(mTaskSurface);
            return;
        }

        if (rootView == null && params.mLayoutResId == 0) {
            throw new IllegalArgumentException("layoutResId and rootView can't both be invalid.");
        }

        outResult.mRootView = rootView;
        rootView = null; // Clear it just in case we use it accidentally
        final Configuration taskConfig = getConfigurationWithOverrides(mTaskInfo);
        if (oldTaskConfig.densityDpi != taskConfig.densityDpi
                || mDisplay == null
                || mDisplay.getDisplayId() != mTaskInfo.displayId) {
            releaseViews();

            if (!obtainDisplayOrRegisterListener()) {
                outResult.mRootView = null;
                return;
            }
            mDecorWindowContext = mContext.createConfigurationContext(taskConfig);
            if (params.mLayoutResId != 0) {
                outResult.mRootView = (T) LayoutInflater.from(mDecorWindowContext)
                                .inflate(params.mLayoutResId, null);
            }
        }

        if (outResult.mRootView == null) {
            outResult.mRootView = (T) LayoutInflater.from(mDecorWindowContext)
                            .inflate(params.mLayoutResId , null);
        }

        // DecorationContainerSurface
        if (mDecorationContainerSurface == null) {
            final SurfaceControl.Builder builder = mSurfaceControlBuilderSupplier.get();
            mDecorationContainerSurface = builder
                    .setName("Decor container of Task=" + mTaskInfo.taskId)
                    .setContainerLayer()
                    .setParent(mTaskSurface)
                    .build();

            startT.setTrustedOverlay(mDecorationContainerSurface, true)
                    .setLayer(mDecorationContainerSurface,
                            TaskConstants.TASK_CHILD_LAYER_WINDOW_DECORATIONS);
        }

        final Rect taskBounds = taskConfig.windowConfiguration.getBounds();
        final Resources resources = mDecorWindowContext.getResources();
        outResult.mDecorContainerOffsetX = -loadDimensionPixelSize(resources, params.mOutsetLeftId);
        outResult.mDecorContainerOffsetY = -loadDimensionPixelSize(resources, params.mOutsetTopId);
        outResult.mWidth = taskBounds.width()
                + loadDimensionPixelSize(resources, params.mOutsetRightId)
                - outResult.mDecorContainerOffsetX;
        outResult.mHeight = taskBounds.height()
                + loadDimensionPixelSize(resources, params.mOutsetBottomId)
                - outResult.mDecorContainerOffsetY;
        startT.setPosition(
                        mDecorationContainerSurface,
                        outResult.mDecorContainerOffsetX, outResult.mDecorContainerOffsetY)
                .setWindowCrop(mDecorationContainerSurface,
                        outResult.mWidth, outResult.mHeight)
                .show(mDecorationContainerSurface);

        // TaskBackgroundSurface
        if (mTaskBackgroundSurface == null) {
            final SurfaceControl.Builder builder = mSurfaceControlBuilderSupplier.get();
            mTaskBackgroundSurface = builder
                    .setName("Background of Task=" + mTaskInfo.taskId)
                    .setEffectLayer()
                    .setParent(mTaskSurface)
                    .build();

            startT.setLayer(mTaskBackgroundSurface, TaskConstants.TASK_CHILD_LAYER_TASK_BACKGROUND);
        }

        float shadowRadius = loadDimension(resources, params.mShadowRadiusId);
        int backgroundColorInt = mTaskInfo.taskDescription.getBackgroundColor();
        mTmpColor[0] = (float) Color.red(backgroundColorInt) / 255.f;
        mTmpColor[1] = (float) Color.green(backgroundColorInt) / 255.f;
        mTmpColor[2] = (float) Color.blue(backgroundColorInt) / 255.f;
        startT.setWindowCrop(mTaskBackgroundSurface, taskBounds.width(),
                        taskBounds.height())
                .setShadowRadius(mTaskBackgroundSurface, shadowRadius)
                .setColor(mTaskBackgroundSurface, mTmpColor)
                .show(mTaskBackgroundSurface);

        // CaptionContainerSurface, CaptionWindowManager
        if (mCaptionContainerSurface == null) {
            final SurfaceControl.Builder builder = mSurfaceControlBuilderSupplier.get();
            mCaptionContainerSurface = builder
                    .setName("Caption container of Task=" + mTaskInfo.taskId)
                    .setContainerLayer()
                    .setParent(mDecorationContainerSurface)
                    .build();
        }

        final int captionHeight = loadDimensionPixelSize(resources, params.mCaptionHeightId);
        final int captionWidth = taskBounds.width();

        startT.setPosition(
                        mCaptionContainerSurface,
                        -outResult.mDecorContainerOffsetX + params.mCaptionX,
                        -outResult.mDecorContainerOffsetY + params.mCaptionY)
                .setWindowCrop(mCaptionContainerSurface, captionWidth, captionHeight)
                .show(mCaptionContainerSurface);

        if (mCaptionWindowManager == null) {
            // Put caption under a container surface because ViewRootImpl sets the destination frame
            // of windowless window layers and BLASTBufferQueue#update() doesn't support offset.
            mCaptionWindowManager = new WindowlessWindowManager(
                    mTaskInfo.getConfiguration(), mCaptionContainerSurface,
                    null /* hostInputToken */);
        }

        // Caption view
        mCaptionWindowManager.setConfiguration(taskConfig);
        final WindowManager.LayoutParams lp =
                new WindowManager.LayoutParams(captionWidth, captionHeight,
                        WindowManager.LayoutParams.TYPE_APPLICATION,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSPARENT);
        lp.setTitle("Caption of Task=" + mTaskInfo.taskId);
        lp.setTrustedOverlay();
        if (mViewHost == null) {
            mViewHost = mSurfaceControlViewHostFactory.create(mDecorWindowContext, mDisplay,
                    mCaptionWindowManager);
            mViewHost.setView(outResult.mRootView, lp);
        } else {
            mViewHost.relayout(lp);
        }

        if (ViewRootImpl.CAPTION_ON_SHELL) {
            outResult.mRootView.setTaskFocusState(mTaskInfo.isFocused);

            // Caption insets
            mCaptionInsetsRect.set(taskBounds);
            mCaptionInsetsRect.bottom =
                    mCaptionInsetsRect.top + captionHeight + params.mCaptionY;
            wct.addRectInsetsProvider(mTaskInfo.token, mCaptionInsetsRect,
                    CAPTION_INSETS_TYPES);
        } else {
            startT.hide(mCaptionContainerSurface);
        }

        // Task surface itself
        Point taskPosition = mTaskInfo.positionInParent;
        mTaskSurfaceCrop.set(
                outResult.mDecorContainerOffsetX,
                outResult.mDecorContainerOffsetY,
                outResult.mWidth + outResult.mDecorContainerOffsetX,
                outResult.mHeight + outResult.mDecorContainerOffsetY);
        startT.show(mTaskSurface);
        finishT.setPosition(mTaskSurface, taskPosition.x, taskPosition.y)
                .setCrop(mTaskSurface, mTaskSurfaceCrop);

        // If a restore is being staged, preserve its tiny taskbar transform across any relayout
        // caused by the reorder-to-front transaction. This prevents a one-frame full-size flash.
        MouklisTaskMotionController.applySurfaceOverride(this, startT, finishT);
    }

    /**
     * Obtains the {@link Display} instance for the display ID in {@link #mTaskInfo} if it exists or
     * registers {@link #mOnDisplaysChangedListener} if it doesn't.
     *
     * @return {@code true} if the {@link Display} instance exists; or {@code false} otherwise
     */
    private boolean obtainDisplayOrRegisterListener() {
        mDisplay = mDisplayController.getDisplay(mTaskInfo.displayId);
        if (mDisplay == null) {
            mDisplayController.addDisplayWindowListener(mOnDisplaysChangedListener);
            return false;
        }
        return true;
    }

    void releaseViews() {
        if (mViewHost != null) {
            mViewHost.release();
            mViewHost = null;
        }

        mCaptionWindowManager = null;

        final SurfaceControl.Transaction t = mSurfaceControlTransactionSupplier.get();
        boolean released = false;
        if (mCaptionContainerSurface != null) {
            t.remove(mCaptionContainerSurface);
            mCaptionContainerSurface = null;
            released = true;
        }

        if (mDecorationContainerSurface != null) {
            t.remove(mDecorationContainerSurface);
            mDecorationContainerSurface = null;
            released = true;
        }

        if (mTaskBackgroundSurface != null) {
            t.remove(mTaskBackgroundSurface);
            mTaskBackgroundSurface = null;
            released = true;
        }

        if (released) {
            t.apply();
        }

        final WindowContainerTransaction wct = mWindowContainerTransactionSupplier.get();
        wct.removeInsetsProvider(mTaskInfo.token, CAPTION_INSETS_TYPES);
        mTaskOrganizer.applyTransaction(wct);
    }

    @Override
    public void close() {
        mDisplayController.removeDisplayWindowListener(mOnDisplaysChangedListener);
        releaseViews();
    }

    /**
     * MouklisOS RC3 Stage 2A: Caption minimize carries the real taskId.
     * Prefer the same taskId registry used by the taskbar path, then retain the token lookup as a
     * compatibility fallback for any older Shell caller that does not know its taskId.
     */
    static boolean requestMouklisMinimize(int taskId, WindowContainerToken taskToken) {
        if (MouklisTaskMotionController.requestByTaskId(
                taskId, MouklisTaskMotionController.ACTION_MINIMIZE)) {
            return true;
        }
        return MouklisTaskMotionController.requestByToken(
                taskToken, MouklisTaskMotionController.ACTION_MINIMIZE);
    }

    static boolean requestMouklisMinimize(WindowContainerToken taskToken) {
        return requestMouklisMinimize(-1, taskToken);
    }

    /**
     * MouklisOS Overview/workspace integration.
     *
     * Workspace visibility must never convert a user-minimized task back into a focused task.
     * Keep the user's minimize state owned by the motion engine and expose only this read/restore
     * bridge to other Shell components in the same package.
     */
    static boolean isMouklisTaskMinimized(int taskId) {
        return MouklisTaskMotionController.isTaskMinimized(taskId);
    }

    static boolean restoreMouklisTaskIfMinimized(int taskId) {
        if (!MouklisTaskMotionController.isTaskMinimized(taskId)) return false;
        return MouklisTaskMotionController.requestByTaskId(
                taskId, MouklisTaskMotionController.ACTION_RESTORE);
    }

    /**
     * MouklisOS Freeform Resize Grip RC2. Shell decorations use a separate input surface, so both
     * Caption and DesktopMode implementations ask this shared predicate whether the emergency
     * inside-corner hit target should be enabled.
     */
    final boolean shouldShowMouklisResizeRecoveryGrip() {
        if (mTaskInfo == null || mDisplay == null || !mTaskInfo.isResizeable
                || mTaskInfo.getWindowingMode()
                        != android.app.WindowConfiguration.WINDOWING_MODE_FREEFORM) {
            return false;
        }

        final Rect bounds = mTaskInfo.getConfiguration().windowConfiguration.getBounds();
        if (bounds == null || bounds.isEmpty()) return false;

        final Point displaySize = new Point();
        mDisplay.getRealSize(displaySize);
        if (displaySize.x <= 0 || displaySize.y <= 0) return false;

        int topReserved = 0;
        int bottomReserved = 0;
        final String raw = Settings.Global.getString(
                mContext.getContentResolver(), "mouklis_desktop_work_area");
        if (raw != null) {
            final String[] parts = raw.split(",", -1);
            if (parts.length == 2) {
                try {
                    final int top = Integer.parseInt(parts[0].trim());
                    final int bottom = Integer.parseInt(parts[1].trim());
                    if (top >= 0 && bottom >= 0 && top + bottom < displaySize.y) {
                        topReserved = top;
                        bottomReserved = bottom;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }

        final float density = Math.max(1f,
                mContext.getResources().getDisplayMetrics().density);
        final int tolerance = Math.max(2, Math.round(8f * density));
        final int workBottom = displaySize.y - bottomReserved;
        final boolean verticallyTrapped = bounds.top <= topReserved + tolerance
                && bounds.bottom >= workBottom - tolerance;

        final boolean visuallyMaximized = bounds.left <= tolerance
                && bounds.right >= displaySize.x - tolerance
                && bounds.width() >= displaySize.x - (tolerance * 2);
        if (visuallyMaximized) return false;

        final boolean alwaysShow = Settings.Secure.getInt(
                mContext.getContentResolver(),
                "mouklis_freeform_resize_grip_always",
                1) != 0;
        return alwaysShow || verticallyTrapped;
    }

    static int loadDimensionPixelSize(Resources resources, int resourceId) {
        if (resourceId == Resources.ID_NULL) {
            return 0;
        }
        return resources.getDimensionPixelSize(resourceId);
    }

    static float loadDimension(Resources resources, int resourceId) {
        if (resourceId == Resources.ID_NULL) {
            return 0;
        }
        return resources.getDimension(resourceId);
    }

    /**
     * Create a window associated with this WindowDecoration.
     * Note that subclass must dispose of this when the task is hidden/closed.
     * @param layoutId layout to make the window from
     * @param t the transaction to apply
     * @param xPos x position of new window
     * @param yPos y position of new window
     * @param width width of new window
     * @param height height of new window
     * @param shadowRadius radius of the shadow of the new window
     * @param cornerRadius radius of the corners of the new window
     * @return the {@link AdditionalWindow} that was added.
     */
    AdditionalWindow addWindow(int layoutId, String namePrefix, SurfaceControl.Transaction t,
            int xPos, int yPos, int width, int height, int shadowRadius, int cornerRadius) {
        final SurfaceControl.Builder builder = mSurfaceControlBuilderSupplier.get();
        SurfaceControl windowSurfaceControl = builder
                .setName(namePrefix + " of Task=" + mTaskInfo.taskId)
                .setContainerLayer()
                .setParent(mDecorationContainerSurface)
                .build();
        View v = LayoutInflater.from(mDecorWindowContext).inflate(layoutId, null);

        t.setPosition(windowSurfaceControl, xPos, yPos)
                .setWindowCrop(windowSurfaceControl, width, height)
                .setShadowRadius(windowSurfaceControl, shadowRadius)
                .setCornerRadius(windowSurfaceControl, cornerRadius)
                .show(windowSurfaceControl);
        final WindowManager.LayoutParams lp =
                new WindowManager.LayoutParams(width, height,
                        WindowManager.LayoutParams.TYPE_APPLICATION,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSPARENT);
        lp.setTitle("Additional window of Task=" + mTaskInfo.taskId);
        lp.setTrustedOverlay();
        WindowlessWindowManager windowManager = new WindowlessWindowManager(mTaskInfo.configuration,
                windowSurfaceControl, null /* hostInputToken */);
        SurfaceControlViewHost viewHost = mSurfaceControlViewHostFactory
                .create(mDecorWindowContext, mDisplay, windowManager);
        viewHost.setView(v, lp);
        return new AdditionalWindow(windowSurfaceControl, viewHost,
                mSurfaceControlTransactionSupplier);
    }


    /**
     * MouklisOS RC3 minimize/restore engine.
     *
     * This deliberately animates the real task SurfaceControl owned by WindowDecoration instead of
     * waiting for a legacy/Shell task transition that Bliss does not create for all minimize paths.
     * Launcher taskbar coordinates and user policy arrive as explicit broadcasts from MouklisOS.
     */
    private static final class MouklisTaskMotionController {
        private static final String TAG = "MouklisWindowMotion";

        static final String ACTION_MINIMIZE = "minimize";
        static final String ACTION_RESTORE = "restore";
        private static final String ACTION_FOCUS = "focus";
        private static final String ACTION_MAXIMIZE = "maximize";
        private static final String ACTION_CLOSE = "close";

        private static final String BROADCAST_TARGET =
                "com.moklas.moklisos.windowmotion.TARGET";
        private static final String BROADCAST_CONFIG =
                "com.moklas.moklisos.windowmotion.CONFIG";
        private static final String BROADCAST_TASK_ACTION =
                "com.moklas.moklisos.windowmotion.TASK_ACTION";
        // RC3: publish the Shell-owned per-task minimize state to Mouklis taskbar.
        private static final String BROADCAST_TASK_STATE_QUERY =
                "com.moklas.moklisos.windowmotion.TASK_STATE_QUERY";
        private static final String BROADCAST_TASK_STATE_CHANGED =
                "com.moklas.moklisos.windowmotion.TASK_STATE_CHANGED";
        private static final String EXTRA_MINIMIZED = "minimized";

        private static final String EXTRA_APP_ID = "appId";
        private static final String EXTRA_TASK_ID = "taskId";
        private static final String EXTRA_ACTION = "action";
        private static final String EXTRA_TARGET_X = "targetX";
        private static final String EXTRA_TARGET_Y = "targetY";
        private static final String EXTRA_ENABLED = "enabled";
        private static final String EXTRA_PROFILE = "profile";
        private static final String EXTRA_SPEED = "speed";
        private static final String EXTRA_FOCUS = "focus";
        private static final String EXTRA_GLIDE = "glide";
        private static final String EXTRA_MAXIMIZE = "maximize";
        private static final String EXTRA_SNAP = "snap";
        private static final String EXTRA_FREEFORM_LEFT = "freeformLeft";
        private static final String EXTRA_FREEFORM_TOP = "freeformTop";
        private static final String EXTRA_FREEFORM_RIGHT = "freeformRight";
        private static final String EXTRA_FREEFORM_BOTTOM = "freeformBottom";

        private static final int PROFILE_EFFICIENT = 0;
        private static final int PROFILE_BALANCED = 1;
        private static final int PROFILE_SMOOTH = 2;

        private static final SparseArray<MotionRecord> sRecords = new SparseArray<>();
        private static final ArrayMap<String, PointF> sTargets = new ArrayMap<>();
        private static final Handler sHandler = new Handler(Looper.getMainLooper());
        private static final PathInterpolator sMinimizeInterpolator =
                new PathInterpolator(0.20f, 0.86f, 0.24f, 1.0f);
        private static final PathInterpolator sRestoreInterpolator =
                new PathInterpolator(0.16f, 1.0f, 0.30f, 1.0f);

        private static Context sContext;
        private static ShellTaskOrganizer sTaskOrganizer;
        private static boolean sReceiverRegistered;

        private static boolean sEnabled = true;
        private static int sProfile = PROFILE_BALANCED;
        private static int sSpeed = 100;
        private static boolean sFocus = true;
        private static boolean sGlide = true;
        private static boolean sMaximize = true;
        private static boolean sSnap = true;

        static void register(WindowDecoration<?> decoration) {
            if (decoration == null || decoration.mTaskInfo == null) return;
            sTaskOrganizer = decoration.mTaskOrganizer;
            final int taskId = decoration.mTaskInfo.taskId;
            MotionRecord record = sRecords.get(taskId);
            final boolean isNewRecord = record == null;
            if (record == null) {
                record = new MotionRecord(taskId);
                sRecords.put(taskId, record);
            }
            record.decoration = decoration;
            record.surface = decoration.mTaskSurface;
            record.token = decoration.mTaskInfo.token;
            record.appId = resolveAppId(decoration.mTaskInfo);
            refreshGeometry(record);
            ensureReceiver(decoration.mContext);
            if (isNewRecord) {
                broadcastTaskState(record, false);
                final MotionRecord openRecord = record;
                sHandler.postDelayed(() -> animateOpen(openRecord), 48);
            }
        }

        static void update(WindowDecoration<?> decoration) {
            if (decoration == null || decoration.mTaskInfo == null) return;
            MotionRecord record = sRecords.get(decoration.mTaskInfo.taskId);
            if (record == null) {
                register(decoration);
                return;
            }
            final float oldX = record.baseX;
            final float oldY = record.baseY;
            final int oldWidth = record.width;
            final int oldHeight = record.height;
            record.decoration = decoration;
            record.surface = decoration.mTaskSurface;
            record.token = decoration.mTaskInfo.token;
            final String resolved = resolveAppId(decoration.mTaskInfo);
            if (resolved != null) record.appId = resolved;
            refreshGeometry(record);
            if (sEnabled && sSnap && !record.minimized && !record.modeTransition
                    && record.animator == null && oldWidth > 1 && oldHeight > 1) {
                final float density = sContext != null ? Math.max(1f,
                        sContext.getResources().getDisplayMetrics().density) : 1f;
                final float threshold = 72f * density;
                final float delta = Math.max(
                        Math.max(Math.abs(record.baseX - oldX), Math.abs(record.baseY - oldY)),
                        Math.max(Math.abs(record.width - oldWidth), Math.abs(record.height - oldHeight)));
                if (delta >= threshold) {
                    final MotionRecord snapRecord = record;
                    sHandler.post(() -> animateSnapSettle(snapRecord));
                }
            }
        }

        static boolean requestByToken(WindowContainerToken taskToken, String action) {
            if (taskToken == null) return false;
            for (int i = 0; i < sRecords.size(); i++) {
                final MotionRecord record = sRecords.valueAt(i);
                if (record != null && record.token != null && record.token.equals(taskToken)) {
                    request(record.taskId, record.appId, action);
                    return true;
                }
            }
            return false;
        }

        static boolean requestByTaskId(int taskId, String action) {
            if (taskId < 0) return false;
            final MotionRecord record = sRecords.get(taskId);
            if (record == null) return false;
            request(record.taskId, record.appId, action);
            return true;
        }

        static boolean isTaskMinimized(int taskId) {
            if (taskId < 0) return false;
            final MotionRecord record = sRecords.get(taskId);
            return record != null && record.minimized;
        }

        static void applySurfaceOverride(WindowDecoration<?> decoration,
                SurfaceControl.Transaction startT, SurfaceControl.Transaction finishT) {
            if (decoration == null || decoration.mTaskInfo == null) return;
            final MotionRecord record = sRecords.get(decoration.mTaskInfo.taskId);
            if (record == null || !record.hasTransform || record.surface == null
                    || !record.surface.isValid()) {
                return;
            }
            applyToTransaction(startT, record);
            if (finishT != startT) {
                applyToTransaction(finishT, record);
            }
        }

        private static void ensureReceiver(Context context) {
            if (sReceiverRegistered || context == null) return;
            sContext = context.getApplicationContext() != null
                    ? context.getApplicationContext() : context;

            final IntentFilter filter = new IntentFilter();
            filter.addAction(BROADCAST_TARGET);
            filter.addAction(BROADCAST_CONFIG);
            filter.addAction(BROADCAST_TASK_ACTION);
            filter.addAction(BROADCAST_TASK_STATE_QUERY);

            final BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent intent) {
                    if (intent == null || intent.getAction() == null) return;
                    final String action = intent.getAction();
                    if (BROADCAST_TARGET.equals(action)) {
                        final String appId = intent.getStringExtra(EXTRA_APP_ID);
                        if (appId == null || appId.isEmpty()) return;
                        final float x = intent.getIntExtra(EXTRA_TARGET_X, Integer.MIN_VALUE);
                        final float y = intent.getIntExtra(EXTRA_TARGET_Y, Integer.MIN_VALUE);
                        if (x != Integer.MIN_VALUE && y != Integer.MIN_VALUE) {
                            sTargets.put(appId, new PointF(x, y));
                        }
                    } else if (BROADCAST_CONFIG.equals(action)) {
                        sEnabled = intent.getBooleanExtra(EXTRA_ENABLED, true);
                        sProfile = clamp(intent.getIntExtra(EXTRA_PROFILE, PROFILE_BALANCED), 0, 3);
                        sSpeed = clamp(intent.getIntExtra(EXTRA_SPEED, 100), 40, 160);
                        sFocus = intent.getBooleanExtra(EXTRA_FOCUS, true);
                        sGlide = intent.getBooleanExtra(EXTRA_GLIDE, true);
                        sMaximize = intent.getBooleanExtra(EXTRA_MAXIMIZE, true);
                        sSnap = intent.getBooleanExtra(EXTRA_SNAP, true);
                        Slog.i(TAG, "config enabled=" + sEnabled + " profile=" + sProfile
                                + " speed=" + sSpeed + " focus=" + sFocus
                                + " glide=" + sGlide + " maximize=" + sMaximize
                                + " snap=" + sSnap);
                    } else if (BROADCAST_TASK_STATE_QUERY.equals(action)) {
                        // Called once after launcher initializes; resynchronizes after launcher restart.
                        for (int i = 0; i < sRecords.size(); i++) {
                            final MotionRecord record = sRecords.valueAt(i);
                            if (record != null && currentInfo(record) != null) {
                                broadcastTaskState(record, record.taskbarMinimized);
                            }
                        }
                    } else if (BROADCAST_TASK_ACTION.equals(action)) {
                        final int taskId = intent.getIntExtra(EXTRA_TASK_ID, -1);
                        final String appId = intent.getStringExtra(EXTRA_APP_ID);
                        final String operation = intent.getStringExtra(EXTRA_ACTION);
                        final int targetX = intent.getIntExtra(EXTRA_TARGET_X, Integer.MIN_VALUE);
                        final int targetY = intent.getIntExtra(EXTRA_TARGET_Y, Integer.MIN_VALUE);
                        if (appId != null && !appId.isEmpty()
                                && targetX != Integer.MIN_VALUE && targetY != Integer.MIN_VALUE) {
                            sTargets.put(appId, new PointF(targetX, targetY));
                        }
                        final int freeformLeft = intent.getIntExtra(EXTRA_FREEFORM_LEFT, Integer.MIN_VALUE);
                        final int freeformTop = intent.getIntExtra(EXTRA_FREEFORM_TOP, Integer.MIN_VALUE);
                        final int freeformRight = intent.getIntExtra(EXTRA_FREEFORM_RIGHT, Integer.MIN_VALUE);
                        final int freeformBottom = intent.getIntExtra(EXTRA_FREEFORM_BOTTOM, Integer.MIN_VALUE);
                        if (taskId >= 0 && freeformLeft != Integer.MIN_VALUE
                                && freeformTop != Integer.MIN_VALUE && freeformRight > freeformLeft
                                && freeformBottom > freeformTop) {
                            final MotionRecord boundsRecord = sRecords.get(taskId);
                            if (boundsRecord != null) {
                                boundsRecord.lastFreeformBounds.set(freeformLeft, freeformTop,
                                        freeformRight, freeformBottom);
                            }
                        }
                        if (taskId >= 0 && operation != null) {
                            request(taskId, appId, operation);
                        }
                    }
                }
            };

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                sContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                sContext.registerReceiver(receiver, filter);
            }
            sReceiverRegistered = true;
            Slog.i(TAG, "RC3 task-surface motion receiver registered");
        }

        private static void broadcastTaskState(MotionRecord record, boolean minimized) {
            if (record == null) return;
            record.taskbarMinimized = minimized;
            if (sContext == null) return;
            final Intent state = new Intent(BROADCAST_TASK_STATE_CHANGED);
            state.setPackage("com.moklas.moklisos");
            state.putExtra(EXTRA_TASK_ID, record.taskId);
            state.putExtra(EXTRA_MINIMIZED, minimized);
            try {
                sContext.sendBroadcast(state);
            } catch (RuntimeException e) {
                Slog.w(TAG, "Unable to publish minimize state task=" + record.taskId, e);
            }
        }

        private static void request(int taskId, String appId, String action) {
            MotionRecord record = sRecords.get(taskId);
            if (record == null) {
                final RunningTaskInfo info = sTaskOrganizer != null
                        ? sTaskOrganizer.getRunningTaskInfo(taskId) : null;
                if (info == null) {
                    Slog.w(TAG, "No task record for action=" + action + " task=" + taskId);
                    return;
                }
                // We can still reorder without animation if a decoration has not been created yet.
                final WindowContainerTransaction wct = new WindowContainerTransaction();
                wct.reorder(info.token, ACTION_RESTORE.equals(action));
                sTaskOrganizer.applyTransaction(wct);
                return;
            }

            if (appId != null && !appId.isEmpty()) record.appId = appId;
            refreshGeometry(record);

            if (ACTION_MINIMIZE.equals(action)) {
                minimize(record);
            } else if (ACTION_RESTORE.equals(action)) {
                restore(record);
            } else if (ACTION_FOCUS.equals(action)) {
                focus(record);
            } else if (ACTION_MAXIMIZE.equals(action)) {
                toggleMaximize(record);
            } else if (ACTION_CLOSE.equals(action)) {
                // Close remains owned by the existing app/window close path in RC3 stage 1.
                Slog.d(TAG, "close marker ignored by RC3 stage-1 task motion task=" + taskId);
            }
        }

        private static void animateOpen(MotionRecord record) {
            if (!sEnabled || sProfile == PROFILE_EFFICIENT || !isSurfaceUsable(record)
                    || record.minimized || record.modeTransition) return;
            cancelAnimator(record);
            refreshGeometry(record);
            final float startScale = sProfile == PROFILE_SMOOTH ? 0.955f : 0.970f;
            final float startAlpha = sProfile == PROFILE_SMOOTH ? 0.70f : 0.80f;
            record.hasTransform = true;
            record.scale = startScale;
            record.alpha = startAlpha;
            record.x = record.baseX + record.width * (1f - startScale) / 2f;
            record.y = record.baseY + record.height * (1f - startScale) / 2f;
            applyNow(record);
            final ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
            record.animator = animator;
            animator.setDuration(durationMs(sProfile == PROFILE_SMOOTH ? 250 : 180));
            animator.setInterpolator(sRestoreInterpolator);
            animator.addUpdateListener(a -> {
                final float p = (float) a.getAnimatedValue();
                final float scale = lerp(startScale, 1f, p);
                record.scale = scale;
                record.alpha = lerp(startAlpha, 1f, p);
                record.x = record.baseX + record.width * (1f - scale) / 2f;
                record.y = record.baseY + record.height * (1f - scale) / 2f;
                applyNow(record);
            });
            animator.addListener(new AnimatorListenerAdapter() {
                private boolean mCancelled;
                @Override public void onAnimationCancel(Animator animation) { mCancelled = true; }
                @Override public void onAnimationEnd(Animator animation) {
                    record.animator = null;
                    if (mCancelled) return;
                    resetSurface(record);
                    Slog.i(TAG, "open settle complete task=" + record.taskId);
                }
            });
            animator.start();
        }

        private static void focus(MotionRecord record) {
            cancelAnimator(record);
            broadcastTaskState(record, false);
            reorder(record, true);
            if (!sEnabled || !sFocus || sProfile == PROFILE_EFFICIENT || !isSurfaceUsable(record)) {
                resetSurface(record);
                record.minimized = false;
                Slog.i(TAG, "direct focus task=" + record.taskId);
                return;
            }
            refreshGeometry(record);
            final float startScale = sProfile == PROFILE_SMOOTH ? 0.965f : 0.978f;
            final float startAlpha = sProfile == PROFILE_SMOOTH ? 0.82f : 0.90f;
            record.hasTransform = true;
            record.minimized = false;
            record.scale = startScale;
            record.alpha = startAlpha;
            record.x = record.baseX + record.width * (1f - startScale) / 2f;
            record.y = record.baseY + record.height * (1f - startScale) / 2f;
            applyNow(record);
            final ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
            record.animator = animator;
            animator.setDuration(durationMs(sProfile == PROFILE_SMOOTH ? 220 : 155));
            animator.setInterpolator(sRestoreInterpolator);
            animator.addUpdateListener(a -> {
                final float p = (float) a.getAnimatedValue();
                final float scale = lerp(startScale, 1f, p);
                record.scale = scale;
                record.alpha = lerp(startAlpha, 1f, p);
                record.x = record.baseX + record.width * (1f - scale) / 2f;
                record.y = record.baseY + record.height * (1f - scale) / 2f;
                applyNow(record);
            });
            animator.addListener(new AnimatorListenerAdapter() {
                private boolean mCancelled;
                @Override public void onAnimationCancel(Animator animation) { mCancelled = true; }
                @Override public void onAnimationEnd(Animator animation) {
                    record.animator = null;
                    if (mCancelled) return;
                    resetSurface(record);
                    Slog.i(TAG, "focus lift complete task=" + record.taskId);
                }
            });
            Slog.i(TAG, "focus lift start task=" + record.taskId);
            animator.start();
        }

        private static void toggleMaximize(MotionRecord record) {
            cancelAnimator(record);
            final RunningTaskInfo info = currentInfo(record);
            if (info == null || info.token == null) return;
            final boolean toFullscreen = info.getWindowingMode()
                    != android.app.WindowConfiguration.WINDOWING_MODE_FULLSCREEN;
            final Rect before = new Rect(info.getConfiguration().windowConfiguration.getBounds());
            if (toFullscreen && !before.isEmpty()) record.lastFreeformBounds.set(before);
            if (!sEnabled || !sMaximize || sProfile == PROFILE_EFFICIENT || !isSurfaceUsable(record)) {
                applyWindowMode(record, info, toFullscreen);
                Slog.i(TAG, "direct window-mode task=" + record.taskId + " fullscreen=" + toFullscreen);
                return;
            }
            record.modeTransition = true;
            refreshGeometry(record);
            final float outScale = sProfile == PROFILE_SMOOTH ? 0.955f : 0.970f;
            final float outAlpha = sProfile == PROFILE_SMOOTH ? 0.62f : 0.74f;
            final float fromX = record.baseX;
            final float fromY = record.baseY;
            record.hasTransform = true;
            record.scale = 1f; record.alpha = 1f; record.x = fromX; record.y = fromY;
            final ValueAnimator outAnimator = ValueAnimator.ofFloat(0f, 1f);
            record.animator = outAnimator;
            outAnimator.setDuration(durationMs(sProfile == PROFILE_SMOOTH ? 125 : 90));
            outAnimator.setInterpolator(sMinimizeInterpolator);
            outAnimator.addUpdateListener(a -> {
                final float p = (float) a.getAnimatedValue();
                final float scale = lerp(1f, outScale, p);
                record.scale = scale;
                record.alpha = lerp(1f, outAlpha, p);
                record.x = fromX + record.width * (1f - scale) / 2f;
                record.y = fromY + record.height * (1f - scale) / 2f;
                applyNow(record);
            });
            outAnimator.addListener(new AnimatorListenerAdapter() {
                private boolean mCancelled;
                @Override public void onAnimationCancel(Animator animation) { mCancelled = true; }
                @Override public void onAnimationEnd(Animator animation) {
                    record.animator = null;
                    if (mCancelled) { record.modeTransition = false; return; }
                    applyWindowMode(record, info, toFullscreen);
                    sHandler.postDelayed(() -> {
                        final RunningTaskInfo updated = currentInfo(record);
                        if (updated == null || !isSurfaceUsable(record)) {
                            record.modeTransition = false; resetSurface(record); return;
                        }
                        refreshGeometry(record);
                        final float startScale = sProfile == PROFILE_SMOOTH ? 0.955f : 0.970f;
                        final float startAlpha = sProfile == PROFILE_SMOOTH ? 0.62f : 0.74f;
                        record.hasTransform = true;
                        record.scale = startScale; record.alpha = startAlpha;
                        record.x = record.baseX + record.width * (1f - startScale) / 2f;
                        record.y = record.baseY + record.height * (1f - startScale) / 2f;
                        applyNow(record);
                        final ValueAnimator inAnimator = ValueAnimator.ofFloat(0f, 1f);
                        record.animator = inAnimator;
                        inAnimator.setDuration(durationMs(sProfile == PROFILE_SMOOTH ? 270 : 195));
                        inAnimator.setInterpolator(sRestoreInterpolator);
                        inAnimator.addUpdateListener(a -> {
                            final float p = (float) a.getAnimatedValue();
                            final float scale = lerp(startScale, 1f, p);
                            record.scale = scale;
                            record.alpha = lerp(startAlpha, 1f, p);
                            record.x = record.baseX + record.width * (1f - scale) / 2f;
                            record.y = record.baseY + record.height * (1f - scale) / 2f;
                            applyNow(record);
                        });
                        inAnimator.addListener(new AnimatorListenerAdapter() {
                            private boolean mInnerCancelled;
                            @Override public void onAnimationCancel(Animator animation) { mInnerCancelled = true; }
                            @Override public void onAnimationEnd(Animator animation) {
                                record.animator = null; record.modeTransition = false;
                                if (mInnerCancelled) return;
                                resetSurface(record);
                                Slog.i(TAG, "window-mode motion complete task=" + record.taskId
                                        + " fullscreen=" + toFullscreen);
                            }
                        });
                        inAnimator.start();
                    }, 52);
                }
            });
            Slog.i(TAG, "window-mode motion start task=" + record.taskId + " fullscreen=" + toFullscreen);
            outAnimator.start();
        }

        private static void applyWindowMode(MotionRecord record, RunningTaskInfo info,
                boolean toFullscreen) {
            final int targetWindowingMode = toFullscreen
                    ? android.app.WindowConfiguration.WINDOWING_MODE_FULLSCREEN
                    : android.app.WindowConfiguration.WINDOWING_MODE_FREEFORM;
            final int displayWindowingMode = info.configuration.windowConfiguration.getDisplayWindowingMode();
            final WindowContainerTransaction wct = new WindowContainerTransaction();
            wct.setWindowingMode(info.token, targetWindowingMode == displayWindowingMode
                    ? android.app.WindowConfiguration.WINDOWING_MODE_UNDEFINED : targetWindowingMode);
            if (toFullscreen) wct.setBounds(info.token, null);
            else if (!record.lastFreeformBounds.isEmpty())
                wct.setBounds(info.token, new Rect(record.lastFreeformBounds));
            wct.reorder(info.token, true);
            final ShellTaskOrganizer organizer = record.decoration != null
                    ? record.decoration.mTaskOrganizer : sTaskOrganizer;
            if (organizer != null) organizer.applyTransaction(wct);
        }

        private static void animateSnapSettle(MotionRecord record) {
            if (!sEnabled || !sSnap || record.modeTransition || record.minimized
                    || record.animator != null || !isSurfaceUsable(record)) return;
            refreshGeometry(record);
            final float startScale = sProfile == PROFILE_SMOOTH ? 0.980f : 0.988f;
            record.hasTransform = true; record.scale = startScale; record.alpha = 0.96f;
            record.x = record.baseX + record.width * (1f - startScale) / 2f;
            record.y = record.baseY + record.height * (1f - startScale) / 2f;
            applyNow(record);
            final ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
            record.animator = animator;
            animator.setDuration(durationMs(sProfile == PROFILE_SMOOTH ? 170 : 120));
            animator.setInterpolator(sRestoreInterpolator);
            animator.addUpdateListener(a -> {
                final float p = (float) a.getAnimatedValue();
                final float scale = lerp(startScale, 1f, p);
                record.scale = scale; record.alpha = lerp(0.96f, 1f, p);
                record.x = record.baseX + record.width * (1f - scale) / 2f;
                record.y = record.baseY + record.height * (1f - scale) / 2f;
                applyNow(record);
            });
            animator.addListener(new AnimatorListenerAdapter() {
                private boolean mCancelled;
                @Override public void onAnimationCancel(Animator animation) { mCancelled = true; }
                @Override public void onAnimationEnd(Animator animation) {
                    record.animator = null; if (mCancelled) return; resetSurface(record);
                }
            });
            animator.start();
        }

        private static void minimize(MotionRecord record) {
            cancelAnimator(record);
            // A minimized task may still report RunningTaskInfo.isVisible=true. Shell owns truth.
            broadcastTaskState(record, true);
            if (!isSurfaceUsable(record)) {
                reorder(record, false);
                return;
            }

            if (!sEnabled || !sGlide || sProfile == PROFILE_EFFICIENT) {
                resetSurface(record);
                record.minimized = true;
                reorder(record, false);
                Slog.i(TAG, "direct minimize task=" + record.taskId);
                return;
            }

            final PointF target = targetFor(record);
            final float endScale = sProfile == PROFILE_SMOOTH ? 0.065f : 0.085f;
            final float endAlpha = sProfile == PROFILE_SMOOTH ? 0.05f : 0.09f;
            final float endX = target.x - (record.width * endScale / 2f);
            final float endY = target.y - (record.height * endScale / 2f);

            record.hasTransform = true;
            record.minimized = false;
            record.scale = 1f;
            record.alpha = 1f;
            record.x = record.baseX;
            record.y = record.baseY;

            final ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
            record.animator = animator;
            animator.setDuration(durationMs(sProfile == PROFILE_SMOOTH ? 390 : 340));
            animator.setInterpolator(sMinimizeInterpolator);
            animator.addUpdateListener(a -> {
                final float p = (float) a.getAnimatedValue();
                record.scale = lerp(1f, endScale, p);
                record.alpha = lerp(1f, endAlpha, p);
                record.x = lerp(record.baseX, endX, p);
                record.y = lerp(record.baseY, endY, p);
                applyNow(record);
            });
            animator.addListener(new AnimatorListenerAdapter() {
                private boolean mCancelled;

                @Override
                public void onAnimationCancel(Animator animation) {
                    mCancelled = true;
                }

                @Override
                public void onAnimationEnd(Animator animation) {
                    if (mCancelled) return;
                    record.scale = endScale;
                    record.alpha = endAlpha;
                    record.x = endX;
                    record.y = endY;
                    record.hasTransform = true;
                    record.minimized = true;
                    applyNow(record);
                    reorder(record, false);
                    Slog.i(TAG, "minimize glide complete task=" + record.taskId
                            + " target=" + Math.round(target.x) + "," + Math.round(target.y));
                }
            });
            Slog.i(TAG, "minimize glide start task=" + record.taskId);
            animator.start();
        }

        private static void restore(MotionRecord record) {
            cancelAnimator(record);
            broadcastTaskState(record, false);
            if (!isSurfaceUsable(record)) {
                reorder(record, true);
                return;
            }

            if (!sEnabled || !sGlide || sProfile == PROFILE_EFFICIENT) {
                reorder(record, true);
                resetSurface(record);
                record.minimized = false;
                Slog.i(TAG, "direct restore task=" + record.taskId);
                return;
            }

            final PointF target = targetFor(record);
            final float startScale = record.hasTransform
                    ? record.scale : (sProfile == PROFILE_SMOOTH ? 0.065f : 0.085f);
            final float startAlpha = record.hasTransform
                    ? record.alpha : (sProfile == PROFILE_SMOOTH ? 0.05f : 0.09f);
            final float startX = record.hasTransform
                    ? record.x : target.x - (record.width * startScale / 2f);
            final float startY = record.hasTransform
                    ? record.y : target.y - (record.height * startScale / 2f);

            record.scale = startScale;
            record.alpha = startAlpha;
            record.x = startX;
            record.y = startY;
            record.hasTransform = true;
            record.minimized = false;
            applyNow(record);

            // Bring the already-transformed surface to the front first. Any relayout caused by the
            // reorder re-applies this transform through applySurfaceOverride(), avoiding a flash.
            reorder(record, true);
            Slog.i(TAG, "restore glide staged task=" + record.taskId);

            sHandler.postDelayed(() -> {
                if (!isSurfaceUsable(record)) return;
                refreshGeometry(record);
                final ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
                record.animator = animator;
                animator.setDuration(durationMs(sProfile == PROFILE_SMOOTH ? 360 : 310));
                animator.setInterpolator(sRestoreInterpolator);
                animator.addUpdateListener(a -> {
                    final float p = (float) a.getAnimatedValue();
                    record.scale = lerp(startScale, 1f, p);
                    record.alpha = lerp(startAlpha, 1f, p);
                    record.x = lerp(startX, record.baseX, p);
                    record.y = lerp(startY, record.baseY, p);
                    applyNow(record);
                });
                animator.addListener(new AnimatorListenerAdapter() {
                    private boolean mCancelled;

                    @Override
                    public void onAnimationCancel(Animator animation) {
                        mCancelled = true;
                    }

                    @Override
                    public void onAnimationEnd(Animator animation) {
                        if (mCancelled) return;
                        resetSurface(record);
                        record.minimized = false;
                        Slog.i(TAG, "restore glide complete task=" + record.taskId);
                    }
                });
                animator.start();
            }, 34);
        }

        private static void reorder(MotionRecord record, boolean onTop) {
            final RunningTaskInfo info = currentInfo(record);
            if (info == null || info.token == null) return;
            final WindowContainerTransaction wct = new WindowContainerTransaction();
            wct.reorder(info.token, onTop);
            final ShellTaskOrganizer organizer = record.decoration != null
                    ? record.decoration.mTaskOrganizer : sTaskOrganizer;
            if (organizer != null) {
                organizer.applyTransaction(wct);
            }
        }

        private static RunningTaskInfo currentInfo(MotionRecord record) {
            if (sTaskOrganizer != null) {
                final RunningTaskInfo current = sTaskOrganizer.getRunningTaskInfo(record.taskId);
                if (current != null) return current;
            }
            if (record.decoration != null && record.decoration.mTaskInfo != null) {
                return record.decoration.mTaskInfo;
            }
            return null;
        }

        private static void refreshGeometry(MotionRecord record) {
            final RunningTaskInfo info = currentInfo(record);
            if (info == null) return;
            record.token = info.token;
            final Rect bounds = info.getConfiguration().windowConfiguration.getBounds();
            if (bounds != null && !bounds.isEmpty()) {
                record.width = Math.max(1, bounds.width());
                record.height = Math.max(1, bounds.height());
            }
            final Point pos = info.positionInParent;
            if (pos != null) {
                record.baseX = pos.x;
                record.baseY = pos.y;
            } else if (bounds != null) {
                record.baseX = bounds.left;
                record.baseY = bounds.top;
            }
            final String resolved = resolveAppId(info);
            if (resolved != null) record.appId = resolved;
        }

        private static PointF targetFor(MotionRecord record) {
            PointF target = record.appId != null ? sTargets.get(record.appId) : null;
            if (target != null) return new PointF(target.x, target.y);

            final Display display = record.decoration != null ? record.decoration.mDisplay : null;
            final Point size = new Point();
            if (display != null) {
                display.getRealSize(size);
            } else if (sContext != null) {
                size.x = sContext.getResources().getDisplayMetrics().widthPixels;
                size.y = sContext.getResources().getDisplayMetrics().heightPixels;
            }
            final float density = sContext != null
                    ? Math.max(1f, sContext.getResources().getDisplayMetrics().density) : 1f;
            return new PointF(size.x / 2f, Math.max(0f, size.y - 34f * density));
        }

        private static boolean isSurfaceUsable(MotionRecord record) {
            return record.surface != null && record.surface.isValid();
        }

        private static void applyNow(MotionRecord record) {
            if (!isSurfaceUsable(record)) return;
            final SurfaceControl.Transaction t = new SurfaceControl.Transaction();
            try {
                applyToTransaction(t, record);
                t.apply();
            } finally {
                t.close();
            }
        }

        private static void applyToTransaction(SurfaceControl.Transaction t, MotionRecord record) {
            if (t == null || !isSurfaceUsable(record)) return;
            t.setMatrix(record.surface, record.scale, 0f, 0f, record.scale)
                    .setPosition(record.surface, record.x, record.y)
                    .setAlpha(record.surface, record.alpha)
                    .show(record.surface);
        }

        private static void resetSurface(MotionRecord record) {
            cancelAnimator(record);
            refreshGeometry(record);
            record.scale = 1f;
            record.alpha = 1f;
            record.x = record.baseX;
            record.y = record.baseY;
            record.hasTransform = false;
            if (!isSurfaceUsable(record)) return;
            final SurfaceControl.Transaction t = new SurfaceControl.Transaction();
            try {
                t.setMatrix(record.surface, 1f, 0f, 0f, 1f)
                        .setPosition(record.surface, record.baseX, record.baseY)
                        .setAlpha(record.surface, 1f);
                t.apply();
            } finally {
                t.close();
            }
        }

        private static void cancelAnimator(MotionRecord record) {
            if (record.animator != null) {
                final ValueAnimator animator = record.animator;
                record.animator = null;
                if (animator.isStarted()) animator.cancel();
            }
        }

        // MouklisOS RC3 Stage 3.1: wider real-hardware speed range.
        // 100 = reference timing; lower values deliberately slow the motion.
        private static long durationMs(int referenceMs) {
            return Math.max(1L, Math.round(referenceMs * 100f / Math.max(1, sSpeed)));
        }

        private static float lerp(float start, float end, float progress) {
            return start + (end - start) * progress;
        }

        private static int clamp(int value, int min, int max) {
            return Math.max(min, Math.min(max, value));
        }

        private static String resolveAppId(RunningTaskInfo info) {
            if (info == null) return null;
            final android.content.ComponentName component = info.baseActivity != null
                    ? info.baseActivity : info.topActivity;
            if (component == null) return null;
            final String className = component.getClassName();
            if ("com.moklas.moklisos.filemanager.FileManagerActivity".equals(className)) {
                return "internal:filemanager";
            } else if ("com.moklas.moklisos.imageviewer.ImageViewerActivity".equals(className)) {
                return "internal:photos";
            } else if ("com.moklas.moklisos.texteditor.TextEditorActivity".equals(className)) {
                return "internal:texteditor";
            } else if ("com.moklas.moklisos.calculator.CalculatorActivity".equals(className)) {
                return "internal:calculator";
            } else if ("com.moklas.moklisos.TerminalActivity".equals(className)) {
                return "internal:terminal";
            } else if ("com.moklas.moklisos.settings.SettingsActivity".equals(className)) {
                return "internal:settings";
            } else if ("com.moklas.moklisos.store.StoreActivity".equals(className)) {
                return "internal:store";
            } else if ("com.moklas.moklisos.diagnostics.DiagnosticsActivity".equals(className)) {
                return "internal:diagnostics";
            }
            return component.getPackageName();
        }

        private static final class MotionRecord {
            final int taskId;
            WindowDecoration<?> decoration;
            SurfaceControl surface;
            WindowContainerToken token;
            String appId;
            ValueAnimator animator;
            float baseX;
            float baseY;
            int width = 1;
            int height = 1;
            float x;
            float y;
            float scale = 1f;
            float alpha = 1f;
            boolean hasTransform;
            boolean minimized;
            // Presentation state retained throughout glide; record.minimized toggles during animation.
            boolean taskbarMinimized;
            boolean modeTransition;
            final Rect lastFreeformBounds = new Rect();

            MotionRecord(int taskId) {
                this.taskId = taskId;
            }
        }
    }

    static class RelayoutParams{
        RunningTaskInfo mRunningTaskInfo;
        int mLayoutResId;
        int mCaptionHeightId;
        int mCaptionWidthId;
        int mShadowRadiusId;

        int mOutsetTopId;
        int mOutsetBottomId;
        int mOutsetLeftId;
        int mOutsetRightId;

        int mCaptionX;
        int mCaptionY;

        void setOutsets(int leftId, int topId, int rightId, int bottomId) {
            mOutsetLeftId = leftId;
            mOutsetTopId = topId;
            mOutsetRightId = rightId;
            mOutsetBottomId = bottomId;
        }

        void setCaptionPosition(int left, int top) {
            mCaptionX = left;
            mCaptionY = top;
        }

        void reset() {
            mLayoutResId = Resources.ID_NULL;
            mCaptionHeightId = Resources.ID_NULL;
            mCaptionWidthId = Resources.ID_NULL;
            mShadowRadiusId = Resources.ID_NULL;

            mOutsetTopId = Resources.ID_NULL;
            mOutsetBottomId = Resources.ID_NULL;
            mOutsetLeftId = Resources.ID_NULL;
            mOutsetRightId = Resources.ID_NULL;

            mCaptionX = 0;
            mCaptionY = 0;
        }
    }

    static class RelayoutResult<T extends View & TaskFocusStateConsumer> {
        int mWidth;
        int mHeight;
        T mRootView;
        int mDecorContainerOffsetX;
        int mDecorContainerOffsetY;

        void reset() {
            mWidth = 0;
            mHeight = 0;
            mDecorContainerOffsetX = 0;
            mDecorContainerOffsetY = 0;
            mRootView = null;
        }
    }

    interface SurfaceControlViewHostFactory {
        default SurfaceControlViewHost create(Context c, Display d, WindowlessWindowManager wmm) {
            return new SurfaceControlViewHost(c, d, wmm);
        }
    }

    /**
     * Subclass for additional windows associated with this WindowDecoration
     */
    static class AdditionalWindow {
        SurfaceControl mWindowSurface;
        SurfaceControlViewHost mWindowViewHost;
        Supplier<SurfaceControl.Transaction> mTransactionSupplier;

        private AdditionalWindow(SurfaceControl surfaceControl,
                SurfaceControlViewHost surfaceControlViewHost,
                Supplier<SurfaceControl.Transaction> transactionSupplier) {
            mWindowSurface = surfaceControl;
            mWindowViewHost = surfaceControlViewHost;
            mTransactionSupplier = transactionSupplier;
        }

        void releaseView() {
            WindowlessWindowManager windowManager = mWindowViewHost.getWindowlessWM();

            if (mWindowViewHost != null) {
                mWindowViewHost.release();
                mWindowViewHost = null;
            }
            windowManager = null;
            final SurfaceControl.Transaction t = mTransactionSupplier.get();
            boolean released = false;
            if (mWindowSurface != null) {
                t.remove(mWindowSurface);
                mWindowSurface = null;
                released = true;
            }
            if (released) {
                t.apply();
            }
        }
    }
}
