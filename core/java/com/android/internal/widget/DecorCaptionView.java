/*
 * Copyright (C) 2015 The Android Open Source Project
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

package com.android.internal.widget;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Point;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.AttributeSet;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.Outline;
import android.view.ViewOutlineProvider;
import android.util.TypedValue;
import android.content.res.Configuration;
import com.android.internal.R;
import com.android.internal.policy.DecorView;
import com.android.internal.policy.PhoneWindow;
import java.util.ArrayList;

/**
 * This class represents the special screen elements to control a window on freeform
 * environment.
 */
public class DecorCaptionView extends ViewGroup implements View.OnTouchListener,
        GestureDetector.OnGestureListener {
    private PhoneWindow mOwner = null;
    private boolean mShow = false;

    private boolean mDragging = false;
    private boolean mOverlayWithAppContent = false;

    private View mCaption;
    private View mContent;
    private View mMaximize;
    private View mClose;

    private int mTouchDownX;
    private int mTouchDownY;
    private boolean mCheckForDragging;
    private int mDragSlop;

    private ArrayList<View> mTouchDispatchList = new ArrayList<>(2);
    private GestureDetector mGestureDetector;
    private final Rect mCloseRect = new Rect();
    private final Rect mMaximizeRect = new Rect();
    private View mClickTarget;
    private int mRootScrollY;

    // MouklisOS Snap Layouts: legacy Android freeform caption hover bridge.
    private static final String MOUKLIS_SNAP_HOVER_DELAY_SETTING = "mouklis_snap_hover_delay_ms";
    private static final String MOUKLIS_SNAP_ACTION_UI = "com.moklas.moklisos.snap.UI";
    private static final String MOUKLIS_LAUNCHER_PACKAGE = "com.moklas.moklisos";
    private static final String MOUKLIS_WORK_AREA_SETTING = "mouklis_desktop_work_area";
    private final Handler mMouklisSnapHandler = new Handler(Looper.getMainLooper());
    private int mMouklisSnapHoverGeneration;

    // أدوات الرسم الخاصة بـ MouklisOS (النسخة المستقرة بدون صور)
    private Paint mDividerPaint;
    private Paint mAppBgPaint;
    private Paint mCaptionPaint;

    public DecorCaptionView(Context context) {
        super(context);
        init(context);
    }

    public DecorCaptionView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init(context);
    }

    public DecorCaptionView(Context context, AttributeSet attrs, int defStyle) {
        super(context, attrs, defStyle);
        init(context);
    }

    private void init(Context context) {
        mDragSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        mGestureDetector = new GestureDetector(context, this);
        setContentDescription(context.getString(R.string.accessibility_freeform_caption,
                context.getPackageManager().getApplicationLabel(context.getApplicationInfo())));

        mDividerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        mDividerPaint.setStrokeWidth(2f);
        mAppBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        mCaptionPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    }

    @Override
    protected void onFinishInflate() {
        super.onFinishInflate();
        mCaption = getChildAt(0);
    }

    public void setPhoneWindow(PhoneWindow owner, boolean show) {
        mOwner = owner;
        mShow = show;
        mOverlayWithAppContent = owner.isOverlayWithDecorCaptionEnabled();
        updateCaptionVisibility();

        // 1. النافذة شفافة بالكامل من الخارج
        mOwner.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));

        // 2. قص النافذة بشكل دائري مثالي عبر الهاردوير
        setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                float radius = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 12f, getResources().getDisplayMetrics());
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
            }
        });
        setClipToOutline(true);

        mMaximize = findViewById(R.id.maximize_window);
        mBack = findViewById(R.id.back_window);
        mMinimize = findViewById(R.id.minimize_window);
        mClose = findViewById(R.id.close_window);

        // MouklisOS Snap Layouts RC3: support the original Android/legacy caption too.
        // A normal click remains Maximize/Restore. The hover delay is user-configurable.
        if (mMaximize != null) {
            mMaximize.setOnHoverListener((view, event) -> {
                if (event.getActionMasked() == MotionEvent.ACTION_HOVER_ENTER) {
                    scheduleMouklisSnapHover(view);
                } else if (event.getActionMasked() == MotionEvent.ACTION_HOVER_EXIT) {
                    mMouklisSnapHoverGeneration++;
                    requestMouklisSnapHoverDismiss();
                }
                return false;
            });
        }

        // إزالة عبث التطبيقات بالأزرار
        if (mMaximize != null) mMaximize.setBackgroundTintList(null);
        if (mClose != null) mClose.setBackgroundTintList(null);
        if (mBack != null) mBack.setBackgroundTintList(null);
        if (mMinimize != null) mMinimize.setBackgroundTintList(null);
        if (mCaption != null) {
            mCaption.setBackgroundTintList(null);
            mCaption.setBackground(null);
        }
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        if (ev.getAction() == MotionEvent.ACTION_DOWN) {
            final int x = (int) ev.getX();
            final int y = (int) ev.getY();
            if (mMaximizeRect.contains(x, y - mRootScrollY)) {
                mClickTarget = mMaximize;
            }
            if (mBackRect.contains(x, y - mRootScrollY)) {
                mClickTarget = mBack;
            }
            if (mMinimizeRect.contains(x, y - mRootScrollY)) {
                mClickTarget = mMinimize;
            }
            if (mCloseRect.contains(x, y - mRootScrollY)) {
                mClickTarget = mClose;
            }
        }
        return mClickTarget != null;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (mClickTarget != null) {
            mGestureDetector.onTouchEvent(event);
            final int action = event.getAction();
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                mClickTarget = null;
            }
            return true;
        }
        return false;
    }

    @Override
    public boolean onTouch(View v, MotionEvent e) {
        final int x = (int) e.getX();
        final int y = (int) e.getY();
        final boolean fromMouse = e.getToolType(e.getActionIndex()) == MotionEvent.TOOL_TYPE_MOUSE;
        final boolean primaryButton = (e.getButtonState() & MotionEvent.BUTTON_PRIMARY) != 0;
        final int actionMasked = e.getActionMasked();
        switch (actionMasked) {
            case MotionEvent.ACTION_DOWN:
                if (!mShow) return false;
                if (!fromMouse || primaryButton) {
                    mCheckForDragging = true;
                    mTouchDownX = x;
                    mTouchDownY = y;
                }
                break;
            case MotionEvent.ACTION_MOVE:
                if (!mDragging && mCheckForDragging && (fromMouse || passedSlop(x, y))) {
                    mCheckForDragging = false;
                    mDragging = true;
                    startMovingTask(e.getRawX(), e.getRawY());
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (!mDragging) break;
                if (actionMasked == MotionEvent.ACTION_UP) finishMovingTask();
                mDragging = false;
                return !mCheckForDragging;
        }
        return mDragging || mCheckForDragging;
    }

    @Override
    public boolean shouldDelayChildPressedState() { return false; }

    private boolean passedSlop(int x, int y) {
        return Math.abs(x - mTouchDownX) > mDragSlop || Math.abs(y - mTouchDownY) > mDragSlop;
    }

    public void onConfigurationChanged(boolean show) {
        mShow = show;
        updateCaptionVisibility();
    }

    @Override
    public void addView(View child, int index, ViewGroup.LayoutParams params) {
        if (!(params instanceof MarginLayoutParams)) {
            throw new IllegalArgumentException("params " + params + " must subclass MarginLayoutParams");
        }
        if (index >= 2 || getChildCount() >= 2) {
            throw new IllegalStateException("DecorCaptionView can only handle 1 client view");
        }
        super.addView(child, 0, params);
        mContent = child;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        final int captionHeight;
        if (mCaption.getVisibility() != View.GONE) {
            measureChildWithMargins(mCaption, widthMeasureSpec, 0, heightMeasureSpec, 0);
            captionHeight = mCaption.getMeasuredHeight();
        } else {
            captionHeight = 0;
        }
        if (mContent != null) {
            if (mOverlayWithAppContent) {
                measureChildWithMargins(mContent, widthMeasureSpec, 0, heightMeasureSpec, 0);
            } else {
                measureChildWithMargins(mContent, widthMeasureSpec, 0, heightMeasureSpec, captionHeight);
            }
        }
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec));
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        final int captionHeight;
        if (mCaption.getVisibility() != View.GONE) {
            mCaption.layout(0, 0, mCaption.getMeasuredWidth(), mCaption.getMeasuredHeight());
            captionHeight = mCaption.getBottom() - mCaption.getTop();
            mMaximize.getHitRect(mMaximizeRect);
            if (mBack != null) mBack.getHitRect(mBackRect);
            if (mMinimize != null) mMinimize.getHitRect(mMinimizeRect);
            mClose.getHitRect(mCloseRect);
        } else {
            captionHeight = 0;
            mBackRect.setEmpty();
            mMinimizeRect.setEmpty();
            mMaximizeRect.setEmpty();
            mCloseRect.setEmpty();
        }

        if (mContent != null) {
            if (mOverlayWithAppContent) {
                mContent.layout(0, 0, mContent.getMeasuredWidth(), mContent.getMeasuredHeight());
            } else {
                mContent.layout(0, captionHeight, mContent.getMeasuredWidth(), captionHeight + mContent.getMeasuredHeight());
            }
        }

        ((DecorView) mOwner.getDecorView()).notifyCaptionHeightChanged();
        if (mBack != null) {
            mOwner.notifyRestrictedCaptionAreaCallback(mBack.getLeft(), mBack.getTop(), mClose.getRight(), mClose.getBottom());
        }
    }

    // --- الرسم النظيف (ألوان صلبة فقط بدون صور) ---
    @Override
    protected void dispatchDraw(Canvas canvas) {
        int nightModeFlags = getContext().getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        boolean isNight = (nightModeFlags == Configuration.UI_MODE_NIGHT_YES);

        // 1. رسم خلفية صلبة لكامل التطبيق
        mAppBgPaint.setColor(isNight ? 0xFF121212 : 0xFFFFFFFF);
        canvas.drawRect(0, 0, getWidth(), getHeight(), mAppBgPaint);

        // 2. رسم خلفية شريط النافذة بلوننا المميز
        if (mCaption != null && mCaption.getVisibility() != GONE) {
            mCaptionPaint.setColor(isNight ? 0xFF202020 : 0xFFF0F0F0);
            canvas.drawRect(0, 0, getWidth(), mCaption.getBottom(), mCaptionPaint);
        }

        super.dispatchDraw(canvas);

        // 3. رسم الخط الفاصل
        if (mShow && mCaption != null && mCaption.getVisibility() != GONE) {
            mDividerPaint.setColor(isNight ? Color.BLACK : 0xFFD3D3D3);
            float y = mCaption.getBottom();
            canvas.drawLine(0, y, getWidth(), y, mDividerPaint);
        }
    }

    private void updateCaptionVisibility() {
        mCaption.setVisibility(mShow ? VISIBLE : GONE);
        mCaption.setOnTouchListener(this);
    }

    private void toggleFreeformWindowingMode() {
        Window.WindowControllerCallback callback = mOwner.getWindowControllerCallback();
        if (callback != null) {
            callback.toggleFreeformWindowingMode();
        }
    }

    public boolean isCaptionShowing() { return mShow; }
    public int getCaptionHeight() { return (mCaption != null) ? mCaption.getHeight() : 0; }

    public void removeContentView() {
        if (mContent != null) {
            removeView(mContent);
            mContent = null;
        }
    }

    public View getCaption() { return mCaption; }

    @Override
    public LayoutParams generateLayoutParams(AttributeSet attrs) {
        return new MarginLayoutParams(getContext(), attrs);
    }

    @Override
    protected LayoutParams generateDefaultLayoutParams() {
        return new MarginLayoutParams(MarginLayoutParams.MATCH_PARENT, MarginLayoutParams.MATCH_PARENT);
    }

    @Override
    protected LayoutParams generateLayoutParams(LayoutParams p) {
        return new MarginLayoutParams(p);
    }

    @Override
    protected boolean checkLayoutParams(ViewGroup.LayoutParams p) {
        return p instanceof MarginLayoutParams;
    }

    @Override
    public boolean onDown(MotionEvent e) { return false; }
    @Override
    public void onShowPress(MotionEvent e) { }

    @Override
    public boolean onSingleTapUp(MotionEvent e) {
        if (mClickTarget == mBack) {
            Context context = getContext();
            if (context instanceof Activity) {
                Activity activity = (Activity) context;
                activity.onBackPressed();
            }
            return true;
        }
        if (mClickTarget == mMinimize) {
            /*
             * MouklisOS RC3 Stage 2B: legacy DecorCaptionView minimize bridge.
             *
             * Bliss' visible freeform title bar is the framework DecorCaptionView, not the
             * WM-Shell CaptionWindowDecorViewModel. The old implementation called
             * Activity.moveTaskToBack(true) directly, which bypassed RC3 and therefore made the
             * window disappear with no glide. Route the real taskId to the already-running RC3
             * SystemUI motion receiver instead. If dispatch itself throws, preserve the original
             * Android/Bliss behavior as a safety fallback.
             */
            final Activity activity = findActivity(getContext());
            if (activity != null) {
                final Intent motionIntent =
                        new Intent("com.moklas.moklisos.windowmotion.TASK_ACTION");
                motionIntent.setPackage("com.android.systemui");
                motionIntent.putExtra("taskId", activity.getTaskId());
                motionIntent.putExtra("action", "minimize");
                try {
                    activity.sendBroadcast(motionIntent);
                    return true;
                } catch (RuntimeException ignored) {
                    return activity.moveTaskToBack(true);
                }
            }
        }
        if (mClickTarget == mMaximize) {
            dismissMouklisSnapUiImmediate();
            // MouklisOS RC3 Stage 3: route the REAL Bliss caption Maximize/Restore to RC3.
            final Activity activity = findActivity(getContext());
            if (activity != null) {
                final Intent motionIntent = new Intent("com.moklas.moklisos.windowmotion.TASK_ACTION");
                motionIntent.setPackage("com.android.systemui");
                motionIntent.putExtra("taskId", activity.getTaskId());
                motionIntent.putExtra("action", "maximize");
                try {
                    activity.sendBroadcast(motionIntent);
                    return true;
                } catch (RuntimeException ignoredMaximize) {
                    toggleFreeformWindowingMode();
                    return true;
                }
            }
            toggleFreeformWindowingMode();
        } else if (mClickTarget == mClose) {
            // MOUKLIS_SMART_WINDOW_CLOSE_RC1: use the app's own close decision only
            // when it explicitly opts in. A generic Back would navigate inside
            // browsers/other apps instead of closing the window. Preserve the
            // existing Text Editor handling until its manifest is migrated.
            final Activity activity = findActivity(getContext());
            if (activity != null && supportsMouklisBackClose(activity)) {
                activity.onBackPressed();
            } else {
                mOwner.dispatchOnWindowDismissed(
                        true /*finishTask*/, false /*suppressWindowTransition*/);
            }
        }
        return true;
    }

    /**
     * DecorCaptionView may be created with a ContextThemeWrapper/DecorContext instead
     * of the Activity directly. Walk the wrapper chain so the official caption X can
     * reach the real Activity reliably.
     */
    private static Activity findActivity(Context context) {
        Context current = context;
        while (current instanceof ContextWrapper) {
            if (current instanceof Activity) {
                return (Activity) current;
            }
            final Context base = ((ContextWrapper) current).getBaseContext();
            if (base == current) {
                break;
            }
            current = base;
        }
        return current instanceof Activity ? (Activity) current : null;
    }

    // Shared opt-in protocol for any desktop-capable Android app. This is NOT a
    // hard-coded application list: an app declares the contract in its own manifest.
    // The app must handle Back as an exit request (including Save/Discard/Cancel)
    // when the official window X is clicked. Missing or false metadata leaves the
    // original task-dismiss behavior unchanged.
    private static final String MOUKLIS_BACK_CLOSE_METADATA =
            "com.moklas.moklisos.WINDOW_CLOSE_VIA_BACK";

    private static boolean supportsMouklisBackClose(Activity activity) {
        // Legacy Text Editor compatibility: must keep working without changing
        // its existing manifest or the user-approved close confirmation.
        if ("com.moklas.moklisos.texteditor.TextEditorActivity"
                .equals(activity.getClass().getName())) {
            return true;
        }
        final PackageManager pm = activity.getPackageManager();
        try {
            final ActivityInfo ai = pm.getActivityInfo(activity.getComponentName(),
                    PackageManager.GET_META_DATA);
            if (ai.metaData != null
                    && ai.metaData.getBoolean(MOUKLIS_BACK_CLOSE_METADATA, false)) {
                return true;
            }
            final ApplicationInfo app = pm.getApplicationInfo(
                    activity.getPackageName(), PackageManager.GET_META_DATA);
            return app.metaData != null
                    && app.metaData.getBoolean(MOUKLIS_BACK_CLOSE_METADATA, false);
        } catch (PackageManager.NameNotFoundException ignored) {
            return false;
        }
    }

    private void scheduleMouklisSnapHover(View maximize) {
        final int generation = ++mMouklisSnapHoverGeneration;
        mMouklisSnapHandler.postDelayed(() -> {
            if (generation != mMouklisSnapHoverGeneration || maximize == null
                    || !maximize.isAttachedToWindow() || !maximize.isHovered()) {
                return;
            }
            showMouklisSnapHover(maximize);
        }, getMouklisSnapHoverDelayMs());
    }

    private long getMouklisSnapHoverDelayMs() {
        final int value = Settings.Secure.getInt(
                getContext().getContentResolver(), MOUKLIS_SNAP_HOVER_DELAY_SETTING, 1000);
        return value == 500 || value == 1000 || value == 2000 || value == 3000 ? value : 1000;
    }

    private void requestMouklisSnapHoverDismiss() {
        final Activity activity = findActivity(getContext());
        if (activity == null) return;
        activity.sendBroadcast(new Intent(MOUKLIS_SNAP_ACTION_UI)
                .setPackage(MOUKLIS_LAUNCHER_PACKAGE)
                .putExtra("visible", false)
                .putExtra("hoverExit", true));
    }

    private void dismissMouklisSnapUiImmediate() {
        final Activity activity = findActivity(getContext());
        if (activity == null) return;
        activity.sendBroadcast(new Intent(MOUKLIS_SNAP_ACTION_UI)
                .setPackage(MOUKLIS_LAUNCHER_PACKAGE)
                .putExtra("visible", false));
    }

    private void showMouklisSnapHover(View maximize) {
        final Activity activity = findActivity(getContext());
        if (activity == null || maximize == null) return;

        final int[] location = new int[2];
        maximize.getLocationOnScreen(location);
        int anchorX = location[0] + Math.max(1, maximize.getWidth()) / 2;
        int anchorY = location[1] + Math.max(1, maximize.getHeight());

        final Point realSize = new Point();
        if (getDisplay() != null) {
            getDisplay().getRealSize(realSize);
        }
        final int displayWidth = Math.max(1,
                realSize.x > 0 ? realSize.x : getResources().getDisplayMetrics().widthPixels);
        final int displayHeight = Math.max(1,
                realSize.y > 0 ? realSize.y : getResources().getDisplayMetrics().heightPixels);
        int topReserved = 0;
        int bottomReserved = 0;
        final String raw = Settings.Global.getString(
                getContext().getContentResolver(), MOUKLIS_WORK_AREA_SETTING);
        if (raw != null) {
            final String[] parts = raw.split(",", -1);
            if (parts.length == 2) {
                try {
                    final int top = Integer.parseInt(parts[0].trim());
                    final int bottom = Integer.parseInt(parts[1].trim());
                    if (top >= 0 && bottom >= 0 && top + bottom < displayHeight) {
                        topReserved = top;
                        bottomReserved = bottom;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }

        // Window-local decor can briefly report (0,0) during a relayout.  Keep the chooser
        // inside the desktop work area in that rare case instead of dropping the request.
        if (anchorX <= 0) anchorX = displayWidth / 2;
        if (anchorY <= 0) anchorY = topReserved + 32;

        final Intent snapIntent = new Intent(MOUKLIS_SNAP_ACTION_UI)
                .setPackage(MOUKLIS_LAUNCHER_PACKAGE)
                .putExtra("visible", true)
                .putExtra("mode", "hover")
                .putExtra("taskId", activity.getTaskId())
                .putExtra("layout", -1)
                .putExtra("zone", -1)
                .putExtra("anchorX", anchorX)
                .putExtra("anchorY", anchorY)
                .putExtra("barLeft", 0)
                .putExtra("barTop", 0)
                .putExtra("barRight", 0)
                .putExtra("barBottom", 0)
                .putExtra("workLeft", 0)
                .putExtra("workTop", topReserved)
                .putExtra("workRight", displayWidth)
                .putExtra("workBottom", Math.max(topReserved + 1, displayHeight - bottomReserved))
                .putExtra("previewLeft", 0)
                .putExtra("previewTop", 0)
                .putExtra("previewRight", 0)
                .putExtra("previewBottom", 0);
        activity.sendBroadcast(snapIntent);
    }

    @Override
    public boolean onScroll(MotionEvent e1, MotionEvent e2, float distanceX, float distanceY) { return false; }
    @Override
    public void onLongPress(MotionEvent e) {
        if (mClickTarget == mMaximize) {
            mMouklisSnapHoverGeneration++;
            showMouklisSnapHover(mMaximize);
        }
    }
    @Override
    public boolean onFling(MotionEvent e1, MotionEvent e2, float velocityX, float velocityY) { return false; }

    private View mBack;
    private View mMinimize;
    private final Rect mBackRect = new Rect();
    private final Rect mMinimizeRect = new Rect();

    public void onRootViewScrollYChanged(int scrollY) {
        if (mCaption != null) {
            mRootScrollY = scrollY;
            mCaption.setTranslationY(scrollY);
        }
    }
}
