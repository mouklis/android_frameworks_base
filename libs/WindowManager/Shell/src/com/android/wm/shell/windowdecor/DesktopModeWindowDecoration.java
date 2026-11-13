/*
 * Copyright (C) 2022 The Android Open Source Project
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

import static android.app.WindowConfiguration.WINDOWING_MODE_FREEFORM;

import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Color;
import android.graphics.Point;
import android.graphics.PointF;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.VectorDrawable;
import android.os.Handler;
import android.provider.Settings;
import android.util.Log;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.SurfaceControl;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.ImageView;
import android.widget.TextView;
import android.window.WindowContainerTransaction;

import com.android.wm.shell.R;
import com.android.wm.shell.ShellTaskOrganizer;
import com.android.wm.shell.common.DisplayController;
import com.android.wm.shell.common.SyncTransactionQueue;
import com.android.wm.shell.desktopmode.DesktopModeStatus;
import com.android.wm.shell.desktopmode.DesktopTasksController;

public class DesktopModeWindowDecoration extends WindowDecoration<WindowDecorLinearLayout> {
    private static final String TAG = "DesktopModeWindowDecoration";
    private final Handler mHandler;
    private final Choreographer mChoreographer;
    private final SyncTransactionQueue mSyncQueue;

    private View.OnClickListener mOnCaptionButtonClickListener;
    private View.OnTouchListener mOnCaptionTouchListener;
    private DragPositioningCallback mDragPositioningCallback;
    private DragResizeInputListener mDragResizeListener;
    private DragDetector mDragDetector;

    private RelayoutParams mRelayoutParams = new RelayoutParams();
    private final int mCaptionMenuHeightId = R.dimen.freeform_decor_caption_menu_height;
    private final WindowDecoration.RelayoutResult<WindowDecorLinearLayout> mResult =
            new WindowDecoration.RelayoutResult<>();

    private boolean mDesktopActive;
    private AdditionalWindow mHandleMenu;
    private final int mHandleMenuWidthId = R.dimen.freeform_decor_caption_menu_width;
    private final int mHandleMenuShadowRadiusId = R.dimen.caption_menu_shadow_radius;
    private final int mHandleMenuCornerRadiusId = R.dimen.caption_menu_corner_radius;
    private PointF mHandleMenuPosition = new PointF();

    // MouklisOS Snap Layouts RC3: DesktopMode handle-menu hover support.
    private int mMouklisFullscreenHoverGeneration;

    DesktopModeWindowDecoration(
            Context context,
            DisplayController displayController,
            ShellTaskOrganizer taskOrganizer,
            ActivityManager.RunningTaskInfo taskInfo,
            SurfaceControl taskSurface,
            Handler handler,
            Choreographer choreographer,
            SyncTransactionQueue syncQueue) {
        super(context, displayController, taskOrganizer, taskInfo, taskSurface);

        mHandler = handler;
        mChoreographer = choreographer;
        mSyncQueue = syncQueue;
        mDesktopActive = DesktopModeStatus.isActive(mContext);
    }

    @Override
    protected Configuration getConfigurationWithOverrides(
            ActivityManager.RunningTaskInfo taskInfo) {
        Configuration configuration = taskInfo.getConfiguration();
        if (DesktopTasksController.isDesktopDensityOverrideSet()) {
            configuration.densityDpi = mContext.getResources().getConfiguration().densityDpi;
        }
        return configuration;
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
    void relayout(ActivityManager.RunningTaskInfo taskInfo) {
        final SurfaceControl.Transaction t = new SurfaceControl.Transaction();
        relayout(taskInfo, t, t);
        mSyncQueue.runInSync(transaction -> {
            transaction.merge(t);
            t.close();
        });
    }

    void relayout(ActivityManager.RunningTaskInfo taskInfo,
            SurfaceControl.Transaction startT, SurfaceControl.Transaction finishT) {
        final int shadowRadiusID = taskInfo.isFocused
                ? R.dimen.freeform_decor_shadow_focused_thickness
                : R.dimen.freeform_decor_shadow_unfocused_thickness;
        final boolean isFreeform =
                taskInfo.getWindowingMode() == WINDOWING_MODE_FREEFORM;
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
        mRelayoutParams.mLayoutResId = R.layout.desktop_mode_window_decor;
        mRelayoutParams.mCaptionHeightId = R.dimen.freeform_decor_caption_height;
        mRelayoutParams.mShadowRadiusId = shadowRadiusID;
        if (isDragResizeable) {
            mRelayoutParams.setOutsets(outsetLeftId, outsetTopId, outsetRightId, outsetBottomId);
        }

        relayout(mRelayoutParams, startT, finishT, wct, oldRootView, mResult);
        mTaskOrganizer.applyTransaction(wct);

        if (mTaskSurface != null && mTaskSurface.isValid()) {
            final boolean visuallyMaximized = isMouklisVisuallyMaximized(taskInfo);
            float cornerRadius = isFreeform && !visuallyMaximized
                    ? (12f * mContext.getResources().getDisplayMetrics().density)
                    : 0f;
            startT.setCornerRadius(mTaskSurface, cornerRadius);
            finishT.setCornerRadius(mTaskSurface, cornerRadius);
        }

        if (mResult.mRootView == null) {
            return;
        }
        if (oldRootView != mResult.mRootView) {
            setupRootView();
        }

        applyMouklisTheme();

        setCaptionVisibility(mTaskInfo.isFocused);

        if (mTaskInfo.isFocused) {
            if (DesktopModeStatus.isProto2Enabled()) {
                updateButtonVisibility();
            } else if (DesktopModeStatus.isProto1Enabled()) {
                boolean desktopCurrentStatus = DesktopModeStatus.isActive(mContext);
                if (mDesktopActive != desktopCurrentStatus) {
                    mDesktopActive = desktopCurrentStatus;
                    setButtonVisibility(mDesktopActive);
                }
            }
        }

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

    /**
     * Mouklis maximizes a task to the dynamic desktop Work Area.  During some freeform ->
     * maximized transitions Android can keep WINDOWING_MODE_FREEFORM even though the task
     * already fills that Work Area.  Radius must follow the visual state, not only the mode.
     */
    private boolean isMouklisVisuallyMaximized(ActivityManager.RunningTaskInfo taskInfo) {
        if (taskInfo.getWindowingMode() != WINDOWING_MODE_FREEFORM) return true;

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
        final View caption = mResult.mRootView.findViewById(R.id.desktop_mode_caption);
        caption.setOnTouchListener(mOnCaptionTouchListener);
        final View handle = caption.findViewById(R.id.caption_handle);
        handle.setOnTouchListener(mOnCaptionTouchListener);
        handle.setOnClickListener(mOnCaptionButtonClickListener);
        if (DesktopModeStatus.isProto1Enabled()) {
            final View back = caption.findViewById(R.id.back_button);
            back.setOnClickListener(mOnCaptionButtonClickListener);
            final View close = caption.findViewById(R.id.close_window);
            close.setOnClickListener(mOnCaptionButtonClickListener);
        }
        updateButtonVisibility();
    }

    private void applyMouklisTheme() {
        if (mResult.mRootView == null) return;
        View caption = mResult.mRootView.findViewById(R.id.desktop_mode_caption);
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

    private void scheduleMouklisSnapHover(View target) {
        final int generation = ++mMouklisFullscreenHoverGeneration;
        mHandler.postDelayed(() -> {
            if (generation != mMouklisFullscreenHoverGeneration || target == null
                    || !target.isAttachedToWindow() || !target.isHovered()) {
                return;
            }
            showMouklisSnapHover(target);
        }, getMouklisSnapHoverDelayMs());
    }

    private long getMouklisSnapHoverDelayMs() {
        final int value = Settings.Secure.getInt(
                mContext.getContentResolver(), "mouklis_snap_hover_delay_ms", 1000);
        return value == 500 || value == 1000 || value == 2000 || value == 3000 ? value : 1000;
    }

    private void showMouklisSnapHover(View target) {
        if (target == null || mTaskInfo == null) return;
        final int[] location = new int[2];
        target.getLocationOnScreen(location);
        int anchorX = location[0] + Math.max(1, target.getWidth()) / 2;
        int anchorY = location[1] + Math.max(1, target.getHeight());
        if (anchorY <= 1) {
            final Rect bounds = mTaskInfo.getConfiguration().windowConfiguration.getBounds();
            final float density = Math.max(1f,
                    mContext.getResources().getDisplayMetrics().density);
            anchorX = bounds.centerX();
            anchorY = bounds.top + Math.round(42f * density);
        }
        MouklisSnapController.showHover(this, anchorX, anchorY);
    }

    private void setupHandleMenu() {
        final View menu = mHandleMenu.mWindowViewHost.getView();
        final View fullscreen = menu.findViewById(R.id.fullscreen_button);
        fullscreen.setOnClickListener(view -> {
            MouklisSnapController.dismissUi();
            mOnCaptionButtonClickListener.onClick(view);
        });
        fullscreen.setOnHoverListener((view, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_HOVER_ENTER) {
                scheduleMouklisSnapHover(view);
            } else if (event.getActionMasked() == MotionEvent.ACTION_HOVER_EXIT) {
                mMouklisFullscreenHoverGeneration++;
                MouklisSnapController.requestHoverDismiss();
            }
            return false;
        });
        fullscreen.setOnLongClickListener(view -> {
            mMouklisFullscreenHoverGeneration++;
            showMouklisSnapHover(view);
            return true;
        });
        final View desktop = menu.findViewById(R.id.desktop_button);
        if (DesktopModeStatus.isProto2Enabled()) {
            desktop.setOnClickListener(mOnCaptionButtonClickListener);
        } else if (DesktopModeStatus.isProto1Enabled()) {
            desktop.setVisibility(View.GONE);
        }
        final View split = menu.findViewById(R.id.split_screen_button);
        split.setOnClickListener(mOnCaptionButtonClickListener);
        final View close = menu.findViewById(R.id.close_button);
        close.setOnClickListener(mOnCaptionButtonClickListener);
        final View collapse = menu.findViewById(R.id.collapse_menu_button);
        collapse.setOnClickListener(mOnCaptionButtonClickListener);
        menu.setOnTouchListener(mOnCaptionTouchListener);

        String packageName = mTaskInfo.baseActivity.getPackageName();
        PackageManager pm = mContext.getApplicationContext().getPackageManager();
        try {
            ApplicationInfo applicationInfo = pm.getApplicationInfo(packageName,
                    PackageManager.ApplicationInfoFlags.of(0));
            final ImageView appIcon = menu.findViewById(R.id.application_icon);
            appIcon.setImageDrawable(pm.getApplicationIcon(applicationInfo));
            final TextView appName = menu.findViewById(R.id.application_name);
            appName.setText(pm.getApplicationLabel(applicationInfo));
        } catch (PackageManager.NameNotFoundException e) {
            Log.w(TAG, "Package not found: " + packageName, e);
        }
    }

    private void setCaptionVisibility(boolean visible) {
        if (!visible) closeHandleMenu();
        if (!DesktopModeStatus.isProto1Enabled()) return;
        final int v = visible ? View.VISIBLE : View.GONE;
        final View captionView = mResult.mRootView.findViewById(R.id.desktop_mode_caption);
        captionView.setVisibility(v);
    }

    void updateButtonVisibility() {
        if (DesktopModeStatus.isProto2Enabled()) {
            setButtonVisibility(mTaskInfo.getWindowingMode() == WINDOWING_MODE_FREEFORM);
        } else if (DesktopModeStatus.isProto1Enabled()) {
            mDesktopActive = DesktopModeStatus.isActive(mContext);
            setButtonVisibility(mDesktopActive);
        }
    }

    void setButtonVisibility(boolean visible) {
        final int visibility = visible && DesktopModeStatus.isProto1Enabled()
                ? View.VISIBLE : View.GONE;
        final View caption = mResult.mRootView.findViewById(R.id.desktop_mode_caption);
        final View back = caption.findViewById(R.id.back_button);
        final View close = caption.findViewById(R.id.close_window);
        back.setVisibility(visibility);
        close.setVisibility(visibility);
    }

    boolean isHandleMenuActive() {
        return mHandleMenu != null;
    }

    void setCaptionColor(int captionColor) {
    }

    private void closeDragResizeListener() {
        if (mDragResizeListener == null) {
            return;
        }
        mDragResizeListener.close();
        mDragResizeListener = null;
    }

    void createHandleMenu() {
        final SurfaceControl.Transaction t = new SurfaceControl.Transaction();
        final Resources resources = mDecorWindowContext.getResources();
        final int captionWidth = mTaskInfo.getConfiguration()
                .windowConfiguration.getBounds().width();
        final int menuWidth = loadDimensionPixelSize(resources, mHandleMenuWidthId);
        final int menuHeight = loadDimensionPixelSize(resources, mCaptionMenuHeightId);
        final int shadowRadius = loadDimensionPixelSize(resources, mHandleMenuShadowRadiusId);
        final int cornerRadius = loadDimensionPixelSize(resources, mHandleMenuCornerRadiusId);

        final int x = mRelayoutParams.mCaptionX + (captionWidth / 2) - (menuWidth / 2)
                - mResult.mDecorContainerOffsetX;
        final int y = mRelayoutParams.mCaptionY - mResult.mDecorContainerOffsetY;
        mHandleMenuPosition.set(x, y);
        String namePrefix = "Caption Menu";
        mHandleMenu = addWindow(R.layout.desktop_mode_decor_handle_menu, namePrefix, t, x, y,
                menuWidth, menuHeight, shadowRadius, cornerRadius);
        mSyncQueue.runInSync(transaction -> {
            transaction.merge(t);
            t.close();
        });
        setupHandleMenu();
    }

    void closeHandleMenu() {
        if (!isHandleMenuActive()) return;
        mHandleMenu.releaseView();
        mHandleMenu = null;
    }

    @Override
    void releaseViews() {
        closeHandleMenu();
        super.releaseViews();
    }

    void closeHandleMenuIfNeeded(MotionEvent ev) {
        if (!isHandleMenuActive()) return;
        if (mHandleMenu.mWindowViewHost.getView().getWidth() == 0) return;

        PointF inputPoint = offsetCaptionLocation(ev);
        if (!pointInView(mHandleMenu.mWindowViewHost.getView(),
                inputPoint.x - mHandleMenuPosition.x - mResult.mDecorContainerOffsetX,
                inputPoint.y - mHandleMenuPosition.y - mResult.mDecorContainerOffsetY)) {
            closeHandleMenu();
        }
    }

    boolean isFocused() {
        return mTaskInfo.isFocused;
    }

    private PointF offsetCaptionLocation(MotionEvent ev) {
        final PointF result = new PointF(ev.getX(), ev.getY());
        final Point positionInParent = mTaskOrganizer.getRunningTaskInfo(mTaskInfo.taskId)
                .positionInParent;
        result.offset(-mRelayoutParams.mCaptionX, -mRelayoutParams.mCaptionY);
        result.offset(-positionInParent.x, -positionInParent.y);
        return result;
    }

    private boolean checkEventInCaptionView(MotionEvent ev, int layoutId) {
        if (mResult.mRootView == null) return false;
        final PointF inputPoint = offsetCaptionLocation(ev);
        final View view = mResult.mRootView.findViewById(layoutId);
        return view != null && pointInView(view, inputPoint.x, inputPoint.y);
    }

    boolean checkTouchEventInHandle(MotionEvent ev) {
        if (isHandleMenuActive()) return false;
        return checkEventInCaptionView(ev, R.id.caption_handle);
    }

    void checkClickEvent(MotionEvent ev) {
        if (mResult.mRootView == null) return;
        if (!isHandleMenuActive()) {
            final View caption = mResult.mRootView.findViewById(R.id.desktop_mode_caption);
            final View handle = caption.findViewById(R.id.caption_handle);
            clickIfPointInView(new PointF(ev.getX(), ev.getY()), handle);
        } else {
            final View menu = mHandleMenu.mWindowViewHost.getView();
            final int captionWidth = mTaskInfo.getConfiguration().windowConfiguration
                    .getBounds().width();
            final int menuX = mRelayoutParams.mCaptionX + (captionWidth / 2)
                    - (menu.getWidth() / 2);
            final PointF inputPoint = new PointF(ev.getX() - menuX, ev.getY());
            final View collapse = menu.findViewById(R.id.collapse_menu_button);
            if (clickIfPointInView(inputPoint, collapse)) return;
        }
    }

    private boolean clickIfPointInView(PointF inputPoint, View v) {
        if (pointInView(v, inputPoint.x, inputPoint.y)) {
            mOnCaptionButtonClickListener.onClick(v);
            return true;
        }
        return false;
    }

    private boolean pointInView(View v, float x, float y) {
        return v != null && v.getLeft() <= x && v.getRight() >= x
                && v.getTop() <= y && v.getBottom() >= y;
    }

    @Override
    public void close() {
        closeDragResizeListener();
        closeHandleMenu();
        super.close();
    }

    static class Factory {

        DesktopModeWindowDecoration create(
                Context context,
                DisplayController displayController,
                ShellTaskOrganizer taskOrganizer,
                ActivityManager.RunningTaskInfo taskInfo,
                SurfaceControl taskSurface,
                Handler handler,
                Choreographer choreographer,
                SyncTransactionQueue syncQueue) {
            return new DesktopModeWindowDecoration(
                    context,
                    displayController,
                    taskOrganizer,
                    taskInfo,
                    taskSurface,
                    handler,
                    choreographer,
                    syncQueue);
        }
    }
}
