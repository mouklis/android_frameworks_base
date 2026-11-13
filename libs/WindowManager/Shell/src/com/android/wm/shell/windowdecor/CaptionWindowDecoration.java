/*
 * Copyright (C) 2023 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.wm.shell.windowdecor;

import android.app.ActivityManager.RunningTaskInfo;
import android.app.WindowConfiguration;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.VectorDrawable;
import android.os.Handler;
import android.provider.Settings;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.PointerIcon;
import android.view.SurfaceControl;
import android.view.SurfaceControlViewHost;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.view.WindowlessWindowManager;
import android.window.WindowContainerTransaction;
import android.graphics.PixelFormat;

import com.android.wm.shell.R;
import com.android.wm.shell.ShellTaskOrganizer;
import com.android.wm.shell.common.DisplayController;
import com.android.wm.shell.common.SyncTransactionQueue;

public class CaptionWindowDecoration extends WindowDecoration<WindowDecorLinearLayout> {
    private final Handler mHandler;
    private final Choreographer mChoreographer;
    private final SyncTransactionQueue mSyncQueue;

    private View.OnClickListener mOnCaptionButtonClickListener;
    private View.OnTouchListener mOnCaptionTouchListener;
    private DragPositioningCallback mDragPositioningCallback;
    private DragResizeInputListener mDragResizeListener;
    private DragDetector mDragDetector;
    private int mMouklisMaximizeHoverGeneration;

    // MOUKLIS_BACKGROUND_CONTROLS_RC11_SHELL_OWNER
    // The controls are hosted by WM Shell on the task decoration surface.  They therefore do
    // not depend on the application's own DecorView/PhoneWindow implementation.
    private SurfaceControl mMouklisBackgroundControlsSurface;
    private SurfaceControlViewHost mMouklisBackgroundControlsHost;
    private MouklisShellBackgroundControlsView mMouklisBackgroundControlsView;

    private RelayoutParams mRelayoutParams = new RelayoutParams();
    private final RelayoutResult<WindowDecorLinearLayout> mResult =
            new RelayoutResult<>();

    CaptionWindowDecoration(
            Context context,
            DisplayController displayController,
            ShellTaskOrganizer taskOrganizer,
            RunningTaskInfo taskInfo,
            SurfaceControl taskSurface,
            Handler handler,
            Choreographer choreographer,
            SyncTransactionQueue syncQueue) {
        super(context, displayController, taskOrganizer, taskInfo, taskSurface);

        mHandler = handler;
        mChoreographer = choreographer;
        mSyncQueue = syncQueue;
    }

    void setCaptionListeners(
            View.OnClickListener onCaptionButtonClickListener,
            View.OnTouchListener onCaptionTouchListener) {
        mOnCaptionButtonClickListener = onCaptionButtonClickListener;
        mOnCaptionTouchListener = onCaptionTouchListener;
    }

    void setDragPositioningCallback(DragPositioningCallback dragPositioningCallback) {
        mDragPositioningCallback = dragPositioningCallback;
    }

    void setDragDetector(DragDetector dragDetector) {
        mDragDetector = dragDetector;
        mDragDetector.setTouchSlop(ViewConfiguration.get(mContext).getScaledTouchSlop());
    }

    @Override
    void relayout(RunningTaskInfo taskInfo) {
        final SurfaceControl.Transaction t = new SurfaceControl.Transaction();
        relayout(taskInfo, t, t);
        mSyncQueue.runInSync(transaction -> {
            transaction.merge(t);
            t.close();
        });
    }

    void relayout(RunningTaskInfo taskInfo,
            SurfaceControl.Transaction startT, SurfaceControl.Transaction finishT) {
        final int shadowRadiusID = taskInfo.isFocused
                ? R.dimen.freeform_decor_shadow_focused_thickness
                : R.dimen.freeform_decor_shadow_unfocused_thickness;
        final boolean isFreeform =
                taskInfo.getWindowingMode() == WindowConfiguration.WINDOWING_MODE_FREEFORM;
        final boolean isDragResizeable = isFreeform && taskInfo.isResizeable;

        final WindowDecorLinearLayout oldRootView = mResult.mRootView;
        final SurfaceControl oldDecorationSurface = mDecorationContainerSurface;
        final WindowContainerTransaction wct = new WindowContainerTransaction();

        final int outsetLeftId = R.dimen.freeform_resize_handle;
        final int outsetTopId = R.dimen.freeform_resize_handle;
        final int outsetRightId = R.dimen.freeform_resize_handle;
        final int outsetBottomId = R.dimen.freeform_resize_handle;

        mRelayoutParams.reset();
        mRelayoutParams.mRunningTaskInfo = taskInfo;
        mRelayoutParams.mLayoutResId = R.layout.caption_window_decor;
        mRelayoutParams.mCaptionHeightId = R.dimen.freeform_decor_caption_height;
        mRelayoutParams.mShadowRadiusId = shadowRadiusID;
        if (isDragResizeable) {
            mRelayoutParams.setOutsets(outsetLeftId, outsetTopId, outsetRightId, outsetBottomId);
        }

        relayout(mRelayoutParams, startT, finishT, wct, oldRootView, mResult);
        mTaskOrganizer.applyTransaction(wct);

        // Floating windows stay rounded; a visually maximized task is always square.
        final boolean visuallyMaximized = isMouklisVisuallyMaximized(taskInfo);
        if (mTaskSurface != null && mTaskSurface.isValid()) {
            float cornerRadius = isFreeform && !visuallyMaximized
                    ? (12f * mContext.getResources().getDisplayMetrics().density)
                    : 0f;
            startT.setCornerRadius(mTaskSurface, cornerRadius);
            finishT.setCornerRadius(mTaskSurface, cornerRadius);
        }

        // RC11: update the task-owned controls even when the normal Shell caption itself is hidden
        // (CAPTION_ON_SHELL=false).  The decoration container remains a trusted task child and is
        // the stable cross-application owner we need.
        updateMouklisShellBackgroundControls(taskInfo, visuallyMaximized);

        if (mResult.mRootView == null) {
            return;
        }
        if (oldRootView != mResult.mRootView) {
            setupRootView();
        }

        // تطبيق اللون النظيف
        applyMouklisTheme();

        if (!isDragResizeable) {
            closeDragResizeListener();
            return;
        }

        if (oldDecorationSurface != mDecorationContainerSurface || mDragResizeListener == null) {
            closeDragResizeListener();
            mDragResizeListener = new DragResizeInputListener(
                    mContext,
                    mHandler,
                    mChoreographer,
                    mDisplay.getDisplayId(),
                    mDecorationContainerSurface,
                    mDragPositioningCallback);
        }

        final int touchSlop = ViewConfiguration.get(mResult.mRootView.getContext())
                .getScaledTouchSlop();
        mDragDetector.setTouchSlop(touchSlop);

        final int resize_handle = mResult.mRootView.getResources()
                .getDimensionPixelSize(R.dimen.freeform_resize_handle);
        final int resize_corner = mResult.mRootView.getResources()
                .getDimensionPixelSize(R.dimen.freeform_resize_corner);
        mDragResizeListener.setGeometry(
                mResult.mWidth, mResult.mHeight, resize_handle, resize_corner, touchSlop,
                shouldShowMouklisResizeRecoveryGrip());
    }

    private int mouklisControlDp(float value) {
        return Math.max(1, Math.round(value
                * mDecorWindowContext.getResources().getDisplayMetrics().density));
    }

    private void updateMouklisShellBackgroundControls(
            RunningTaskInfo taskInfo, boolean visuallyMaximized) {
        final int windowStyle = Settings.Secure.getInt(
                mContext.getContentResolver(), "mouklis_window_style", 0);
        final int exclusiveTaskId = Settings.Global.getInt(
                mContext.getContentResolver(), "mouklis_exclusive_task_id", -1);
        final int mode = taskInfo != null
                ? taskInfo.getWindowingMode() : WindowConfiguration.WINDOWING_MODE_UNDEFINED;
        final boolean supportedMode = mode == WindowConfiguration.WINDOWING_MODE_FREEFORM
                || mode == WindowConfiguration.WINDOWING_MODE_FULLSCREEN;

        final boolean shouldShow = taskInfo != null
                && taskInfo.getActivityType() == WindowConfiguration.ACTIVITY_TYPE_STANDARD
                && taskInfo.isVisible
                && !taskInfo.isFocused
                && supportedMode
                && visuallyMaximized
                && windowStyle == 0  // Mouklis Integrated only. Classic is a hard opt-out.
                && exclusiveTaskId != taskInfo.taskId
                && mDecorationContainerSurface != null
                && mDecorationContainerSurface.isValid();

        if (!shouldShow) {
            releaseMouklisShellBackgroundControls();
            return;
        }

        final Rect taskBounds = taskInfo.getConfiguration().windowConfiguration.getBounds();
        if (taskBounds == null || taskBounds.isEmpty()) {
            releaseMouklisShellBackgroundControls();
            return;
        }

        final int width = mouklisControlDp(94f);
        final int height = mouklisControlDp(34f);
        final int edge = mouklisControlDp(10f);
        final int top = mouklisControlDp(8f);

        // MOUKLIS_BACKGROUND_CONTROLS_RC11_2_WORK_AREA_POSITION
        // The Mouklis Top Bar is an overlay above the app/task surface.  A fullscreen or
        // visually-maximized Task can therefore still start at display Y=0 even though the
        // usable desktop Work Area begins below the Top Bar.  The RC11 controls were positioned
        // only relative to the Task's own content origin, which put them underneath that overlay.
        // Convert the published display-space Work Area top into this Task's local coordinates.
        int topReserved = 0;
        final String workAreaForControls = Settings.Global.getString(
                mContext.getContentResolver(), "mouklis_desktop_work_area");
        if (workAreaForControls != null) {
            final String[] workAreaParts = workAreaForControls.split(",", -1);
            if (workAreaParts.length >= 1) {
                try {
                    topReserved = Math.max(0, Integer.parseInt(workAreaParts[0].trim()));
                } catch (NumberFormatException ignored) {
                    topReserved = 0;
                }
            }
        }
        final int workAreaTopInTask = Math.max(0, topReserved - taskBounds.top);

        if (taskBounds.width() <= width + edge * 2) {
            releaseMouklisShellBackgroundControls();
            return;
        }

        String theme = Settings.Secure.getString(
                mContext.getContentResolver(), "mouklis_window_controls_theme");
        if (!"mac".equals(theme) && !"windows".equals(theme)) {
            theme = "windows";
        }
        String position = Settings.Secure.getString(
                mContext.getContentResolver(), "mouklis_window_controls_position");
        if (!"left".equals(position) && !"right".equals(position)) {
            position = "right";
        }

        final int contentLeft = -mResult.mDecorContainerOffsetX;
        final int contentTop = -mResult.mDecorContainerOffsetY;
        final int x = "left".equals(position)
                ? contentLeft + edge
                : contentLeft + taskBounds.width() - width - edge;
        final int y = contentTop + workAreaTopInTask + top;

        if (mMouklisBackgroundControlsSurface == null
                || !mMouklisBackgroundControlsSurface.isValid()
                || mMouklisBackgroundControlsHost == null
                || mMouklisBackgroundControlsView == null) {
            releaseMouklisShellBackgroundControls();

            mMouklisBackgroundControlsView =
                    new MouklisShellBackgroundControlsView(mDecorWindowContext);
            mMouklisBackgroundControlsView.setControlStyle(theme, position);

            final SurfaceControl.Builder builder = mSurfaceControlBuilderSupplier.get();
            mMouklisBackgroundControlsSurface = builder
                    .setName("Mouklis background controls of Task=" + taskInfo.taskId)
                    .setContainerLayer()
                    .setParent(mDecorationContainerSurface)
                    .build();

            final SurfaceControl.Transaction t = mSurfaceControlTransactionSupplier.get();
            t.setPosition(mMouklisBackgroundControlsSurface, x, y)
                    .setWindowCrop(mMouklisBackgroundControlsSurface, width, height)
                    .setCornerRadius(mMouklisBackgroundControlsSurface, mouklisControlDp(10f))
                    .setLayer(mMouklisBackgroundControlsSurface, 100)
                    .show(mMouklisBackgroundControlsSurface)
                    .apply();

            final WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    width, height,
                    WindowManager.LayoutParams.TYPE_APPLICATION,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                    PixelFormat.TRANSPARENT);
            lp.setTitle("Mouklis background controls of Task=" + taskInfo.taskId);
            lp.setTrustedOverlay();

            final WindowlessWindowManager windowManager = new WindowlessWindowManager(
                    taskInfo.getConfiguration(), mMouklisBackgroundControlsSurface,
                    null /* hostInputToken */);
            mMouklisBackgroundControlsHost = mSurfaceControlViewHostFactory.create(
                    mDecorWindowContext, mDisplay, windowManager);
            mMouklisBackgroundControlsHost.setView(mMouklisBackgroundControlsView, lp);
            return;
        }

        mMouklisBackgroundControlsView.setControlStyle(theme, position);
        final SurfaceControl.Transaction t = mSurfaceControlTransactionSupplier.get();
        t.setPosition(mMouklisBackgroundControlsSurface, x, y)
                .setWindowCrop(mMouklisBackgroundControlsSurface, width, height)
                .setLayer(mMouklisBackgroundControlsSurface, 100)
                .show(mMouklisBackgroundControlsSurface)
                .apply();
    }

    private void releaseMouklisShellBackgroundControls() {
        if (mMouklisBackgroundControlsHost != null) {
            mMouklisBackgroundControlsHost.release();
            mMouklisBackgroundControlsHost = null;
        }
        if (mMouklisBackgroundControlsSurface != null) {
            if (mMouklisBackgroundControlsSurface.isValid()) {
                final SurfaceControl.Transaction t = mSurfaceControlTransactionSupplier.get();
                t.remove(mMouklisBackgroundControlsSurface).apply();
            }
            mMouklisBackgroundControlsSurface = null;
        }
        mMouklisBackgroundControlsView = null;
    }

    private void dispatchMouklisShellBackgroundControl(int viewId) {
        if (mOnCaptionButtonClickListener == null) {
            return;
        }
        final View proxy = new View(mDecorWindowContext);
        proxy.setId(viewId);
        mOnCaptionButtonClickListener.onClick(proxy);
    }

    private final class MouklisShellBackgroundControlsView extends View {
        private static final int CONTROL_CLOSE = 0;
        private static final int CONTROL_TOGGLE = 1;
        private static final int CONTROL_MINIMIZE = 2;

        private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private String mTheme = "windows";
        private String mPosition = "right";
        private int mHoveredSlot = -1;
        private int mPressedSlot = -1;

        MouklisShellBackgroundControlsView(Context context) {
            super(context);
            mStroke.setStyle(Paint.Style.STROKE);
            mStroke.setStrokeCap(Paint.Cap.ROUND);
            setClickable(true);
            setFocusable(false);
            setPointerIcon(PointerIcon.getSystemIcon(context, PointerIcon.TYPE_HAND));
            setContentDescription("MouklisOS background window controls");
        }

        void setControlStyle(String theme, String position) {
            mTheme = "mac".equals(theme) ? "mac" : "windows";
            mPosition = "left".equals(position) ? "left" : "right";
            invalidate();
        }

        private int actionForSlot(int slot) {
            if ("left".equals(mPosition)) {
                return slot == 0 ? CONTROL_CLOSE
                        : (slot == 1 ? CONTROL_TOGGLE : CONTROL_MINIMIZE);
            }
            return slot == 0 ? CONTROL_MINIMIZE
                    : (slot == 1 ? CONTROL_TOGGLE : CONTROL_CLOSE);
        }

        private int slotForX(float x) {
            final float innerLeft = mouklisControlDp(8f);
            final float innerRight = getWidth() - mouklisControlDp(8f);
            if (x < innerLeft || x > innerRight) {
                return -1;
            }
            final float span = Math.max(1f, innerRight - innerLeft);
            return Math.min(2, Math.max(0, (int) ((x - innerLeft) / (span / 3f))));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);

            final float radius = mouklisControlDp(10f);
            final int nightMask = getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK;
            final boolean darkMode = nightMask == Configuration.UI_MODE_NIGHT_YES;

            mPaint.setStyle(Paint.Style.FILL);
            mPaint.setShader(new LinearGradient(
                    0f, 0f, 0f, getHeight(),
                    darkMode ? 0xA0121519 : 0x3AFFFFFF,
                    darkMode ? 0x78101216 : 0x18FFFFFF,
                    Shader.TileMode.CLAMP));
            canvas.drawRoundRect(0f, 0f, getWidth(), getHeight(), radius, radius, mPaint);
            mPaint.setShader(null);

            mStroke.setStrokeWidth(Math.max(1f, mouklisControlDp(0.8f)));
            mStroke.setColor(darkMode ? 0x48FFFFFF : 0x8CFFFFFF);
            canvas.drawRoundRect(
                    mStroke.getStrokeWidth() / 2f,
                    mStroke.getStrokeWidth() / 2f,
                    getWidth() - mStroke.getStrokeWidth() / 2f,
                    getHeight() - mStroke.getStrokeWidth() / 2f,
                    radius, radius, mStroke);

            final float left = mouklisControlDp(8f);
            final float span = getWidth() - mouklisControlDp(16f);
            final float slotWidth = span / 3f;
            final float cy = getHeight() / 2f;

            for (int slot = 0; slot < 3; slot++) {
                final int action = actionForSlot(slot);
                final float cx = left + slotWidth * (slot + 0.5f);
                final boolean hovered = slot == mHoveredSlot;
                final boolean pressed = slot == mPressedSlot;

                if ("mac".equals(mTheme)) {
                    final int color = action == CONTROL_CLOSE
                            ? 0xFFFF5F56
                            : (action == CONTROL_TOGGLE ? 0xFF27C93F : 0xFF2D9CDB);
                    mPaint.setColor(color);
                    canvas.drawCircle(cx, cy, mouklisControlDp(6f), mPaint);
                    if (hovered || pressed) {
                        drawControlGlyph(canvas, action, cx, cy,
                                0x99000000, mouklisControlDp(7f));
                    }
                } else {
                    mPaint.setColor(action == CONTROL_CLOSE
                            ? (pressed ? 0xFFD80B18 : 0xFFFF0000)
                            : (hovered ? 0xFFE6E6E6 : 0xFFD3D3D3));
                    canvas.drawCircle(cx, cy, mouklisControlDp(8f), mPaint);
                    drawControlGlyph(canvas, action, cx, cy,
                            action == CONTROL_CLOSE ? Color.WHITE : 0xFFFF0000,
                            mouklisControlDp(9f));
                }
            }
        }

        private void drawControlGlyph(Canvas canvas, int action, float cx, float cy,
                int color, float size) {
            mStroke.setStyle(Paint.Style.STROKE);
            mStroke.setStrokeCap(Paint.Cap.ROUND);
            mStroke.setStrokeWidth(Math.max(1.4f, mouklisControlDp(1.1f)));
            mStroke.setColor(color);
            final float half = size / 2f;

            if (action == CONTROL_CLOSE) {
                canvas.drawLine(cx - half, cy - half, cx + half, cy + half, mStroke);
                canvas.drawLine(cx + half, cy - half, cx - half, cy + half, mStroke);
            } else if (action == CONTROL_MINIMIZE) {
                canvas.drawLine(cx - half, cy + half * 0.35f,
                        cx + half, cy + half * 0.35f, mStroke);
            } else {
                final float top = cy - half * 0.78f;
                final float bottom = cy + half * 0.78f;
                canvas.drawRect(cx - half * 0.82f, top,
                        cx + half * 0.82f, bottom, mStroke);
            }
        }

        @Override
        public boolean onHoverEvent(MotionEvent event) {
            final int old = mHoveredSlot;
            mHoveredSlot = event.getActionMasked() == MotionEvent.ACTION_HOVER_EXIT
                    ? -1 : slotForX(event.getX());
            if (old != mHoveredSlot) {
                invalidate();
            }
            return true;
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            final int slot = slotForX(event.getX());
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    mPressedSlot = slot;
                    invalidate();
                    return slot >= 0;
                case MotionEvent.ACTION_MOVE:
                    if (mPressedSlot >= 0 && slot != mPressedSlot) {
                        mPressedSlot = -1;
                        invalidate();
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    final int pressed = mPressedSlot;
                    mPressedSlot = -1;
                    invalidate();
                    if (pressed >= 0 && pressed == slot) {
                        performClick();
                        performMouklisControlAction(actionForSlot(pressed));
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    mPressedSlot = -1;
                    invalidate();
                    return true;
                default:
                    return true;
            }
        }

        @Override
        public boolean performClick() {
            super.performClick();
            return true;
        }

        private void performMouklisControlAction(int action) {
            if (action == CONTROL_CLOSE) {
                releaseMouklisShellBackgroundControls();
                dispatchMouklisShellBackgroundControl(R.id.close_window);
            } else if (action == CONTROL_TOGGLE) {
                releaseMouklisShellBackgroundControls();
                dispatchMouklisShellBackgroundControl(R.id.maximize_window);
            } else if (action == CONTROL_MINIMIZE) {
                releaseMouklisShellBackgroundControls();
                dispatchMouklisShellBackgroundControl(R.id.minimize_window);
            }
        }
    }

    /** Same visual-maximize rule as DesktopModeWindowDecoration. */
    private boolean isMouklisVisuallyMaximized(RunningTaskInfo taskInfo) {
        if (taskInfo.getWindowingMode() != WindowConfiguration.WINDOWING_MODE_FREEFORM) return true;

        final Rect bounds = taskInfo.getConfiguration().windowConfiguration.getBounds();
        if (bounds == null || bounds.isEmpty()) return false;

        final Point displaySize = new Point();
        mDisplay.getRealSize(displaySize);
        if (displaySize.x <= 0 || displaySize.y <= 0) return false;

        int topReserved = 0;
        int bottomReserved = 0;
        final String workArea = Settings.Global.getString(
                mContext.getContentResolver(), "mouklis_desktop_work_area");
        if (workArea != null) {
            final String[] parts = workArea.split(",", -1);
            if (parts.length >= 2) {
                try {
                    topReserved = Math.max(0, Integer.parseInt(parts[0].trim()));
                    bottomReserved = Math.max(0, Integer.parseInt(parts[1].trim()));
                } catch (NumberFormatException ignored) {
                    topReserved = 0;
                    bottomReserved = 0;
                }
            }
        }

        final int expectedBottom = Math.max(topReserved, displaySize.y - bottomReserved);
        final int workHeight = Math.max(1, expectedBottom - topReserved);
        final float density = Math.max(1f,
                mContext.getResources().getDisplayMetrics().density);

        /*
         * A Mouklis maximize can keep WINDOWING_MODE_FREEFORM and differ from the published
         * Work Area by decoration/inset pixels.  Use a visual coverage rule instead of the old
         * 2dp exact-edge test.  The horizontal check stays tight; vertically we allow at most
         * the current bar reservation plus a small margin.  Large ordinary floating windows
         * therefore remain rounded, while a true Work-Area-sized maximize becomes square.
         */
        final int horizontalTolerance = Math.max(
                Math.round(12f * density), displaySize.x / 160);
        final int verticalTolerance = Math.max(
                Math.round(12f * density),
                Math.max(topReserved, bottomReserved) + Math.round(8f * density));

        final boolean fillsWidth =
                bounds.width() >= displaySize.x - (horizontalTolerance * 2);
        final boolean fillsHeight =
                bounds.height() >= workHeight - verticalTolerance;
        final boolean touchesHorizontalEdges =
                Math.abs(bounds.left) <= horizontalTolerance
                        && Math.abs(bounds.right - displaySize.x) <= horizontalTolerance;
        final boolean followsWorkAreaVertically =
                Math.abs(bounds.top - topReserved) <= verticalTolerance
                        && Math.abs(bounds.bottom - expectedBottom) <= verticalTolerance;

        return fillsWidth && fillsHeight
                && touchesHorizontalEdges && followsWorkAreaVertically;
    }

    private void setupRootView() {
        final View caption = mResult.mRootView.findViewById(R.id.caption);
        caption.setOnTouchListener(mOnCaptionTouchListener);
        final View close = caption.findViewById(R.id.close_window);
        close.setOnClickListener(mOnCaptionButtonClickListener);
        final View back = caption.findViewById(R.id.back_button);
        back.setOnClickListener(mOnCaptionButtonClickListener);
        final View minimize = caption.findViewById(R.id.minimize_window);
        minimize.setOnClickListener(mOnCaptionButtonClickListener);
        final View maximize = caption.findViewById(R.id.maximize_window);
        maximize.setOnClickListener(view -> {
            MouklisSnapController.dismissUi();
            mOnCaptionButtonClickListener.onClick(view);
        });
        maximize.setOnHoverListener((view, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_HOVER_ENTER) {
                scheduleMouklisSnapHover(view);
            } else if (event.getActionMasked() == MotionEvent.ACTION_HOVER_EXIT) {
                mMouklisMaximizeHoverGeneration++;
                MouklisSnapController.requestHoverDismiss();
            }
            return false;
        });
        maximize.setOnLongClickListener(view -> {
            mMouklisMaximizeHoverGeneration++;
            showMouklisSnapHover(view);
            return true;
        });
    }

    private void scheduleMouklisSnapHover(View maximize) {
        final int generation = ++mMouklisMaximizeHoverGeneration;
        mHandler.postDelayed(() -> {
            if (generation != mMouklisMaximizeHoverGeneration || maximize == null
                    || !maximize.isAttachedToWindow() || !maximize.isHovered()) {
                return;
            }
            showMouklisSnapHover(maximize);
        }, getMouklisSnapHoverDelayMs());
    }

    private long getMouklisSnapHoverDelayMs() {
        final int value = Settings.Secure.getInt(
                mContext.getContentResolver(), "mouklis_snap_hover_delay_ms", 1000);
        return value == 500 || value == 1000 || value == 2000 || value == 3000 ? value : 1000;
    }

    private void showMouklisSnapHover(View maximize) {
        if (maximize == null || mTaskInfo == null) return;
        final int[] location = new int[2];
        maximize.getLocationOnScreen(location);
        int anchorX = location[0] + Math.max(1, maximize.getWidth()) / 2;
        int anchorY = location[1] + Math.max(1, maximize.getHeight());

        // Windowless decorations can briefly report a zero screen location during relayout.
        // Fall back to the live task bounds so the chooser still opens under the caption.
        if (anchorY <= 1) {
            final Rect bounds = mTaskInfo.getConfiguration().windowConfiguration.getBounds();
            final float density = Math.max(1f,
                    mContext.getResources().getDisplayMetrics().density);
            anchorX = bounds.right - Math.round(72f * density);
            anchorY = bounds.top + Math.round(34f * density);
        }
        MouklisSnapController.showHover(this, anchorX, anchorY);
    }

    // اللون فقط بدون LayerDrawable
    private void applyMouklisTheme() {
        if (mResult.mRootView == null) return;
        View caption = mResult.mRootView.findViewById(R.id.caption);
        if (caption != null) {
            int nightModeFlags = mContext.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
            boolean isNightMode = (nightModeFlags == Configuration.UI_MODE_NIGHT_YES);
            int targetColor = isNightMode ? 0xFF202020 : 0xFFF0F0F0;
            
            Drawable bg = caption.getBackground();
            if (bg instanceof GradientDrawable) {
                ((GradientDrawable) bg).setColor(targetColor);
            } else {
                caption.setBackgroundColor(targetColor);
            }
        }
    }

    void setCaptionColor(int captionColor) {
        if (mResult.mRootView == null) return;

        final View caption = mResult.mRootView.findViewById(R.id.caption);
        final View back = caption.findViewById(R.id.back_button);
        final View minimize = caption.findViewById(R.id.minimize_window);
        final View maximize = caption.findViewById(R.id.maximize_window);
        final View close = caption.findViewById(R.id.close_window);

        if (back != null) back.setBackgroundTintList(null);
        if (minimize != null) minimize.setBackgroundTintList(null);
        if (maximize != null) maximize.setBackgroundTintList(null);
        if (close != null) close.setBackgroundTintList(null);
    }

    private void closeDragResizeListener() {
        if (mDragResizeListener == null) {
            return;
        }
        mDragResizeListener.close();
        mDragResizeListener = null;
    }

    @Override
    void releaseViews() {
        releaseMouklisShellBackgroundControls();
        super.releaseViews();
    }

    @Override
    public void close() {
        mMouklisMaximizeHoverGeneration++;
        closeDragResizeListener();
        super.close();
    }
}
