/*
 * MouklisOS Window Motion - legacy WindowManager path
 *
 * Bliss 16 in MouklisOS runs with Shell Transitions disabled by default.  This helper keeps
 * MouklisOS motion in the legacy AppTransition / SurfaceAnimator path that is actually active.
 */
package com.android.server.wm;

import static android.app.WindowConfiguration.WINDOWING_MODE_FREEFORM;
import static android.app.WindowConfiguration.WINDOWING_MODE_FULLSCREEN;
import static android.view.WindowManager.TRANSIT_OLD_ACTIVITY_CLOSE;
import static android.view.WindowManager.TRANSIT_OLD_ACTIVITY_OPEN;
import static android.view.WindowManager.TRANSIT_OLD_TASK_CLOSE;
import static android.view.WindowManager.TRANSIT_OLD_TASK_OPEN;
import static android.view.WindowManager.TRANSIT_OLD_TASK_TO_BACK;
import static android.view.WindowManager.TRANSIT_OLD_TASK_TO_FRONT;

import android.annotation.Nullable;
import android.content.ComponentName;
import android.content.Context;
import android.graphics.Matrix;
import android.graphics.Point;
import android.graphics.Rect;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.WindowManager.TransitionOldType;
import android.view.animation.AlphaAnimation;
import android.view.animation.Animation;
import android.view.animation.AnimationSet;
import android.view.animation.PathInterpolator;
import android.view.animation.ScaleAnimation;
import android.view.animation.Transformation;
import android.view.animation.TranslateAnimation;

/** Runtime policy and animation factory for MouklisOS desktop-window motion. */
final class MouklisLegacyWindowMotion {
    private MouklisLegacyWindowMotion() {}

    static final String KEY_ENABLED = "mouklis_window_motion_enabled";
    static final String KEY_PROFILE = "mouklis_window_motion_profile";
    static final String KEY_SPEED = "mouklis_window_motion_speed";
    static final String KEY_FOCUS = "mouklis_window_motion_focus";
    static final String KEY_GLIDE = "mouklis_window_motion_glide";
    static final String KEY_MAXIMIZE = "mouklis_window_motion_maximize";

    private static final String TARGET_PREFIX = "mouklis_window_motion_target_";
    private static final String ACTION_PREFIX = "mouklis_window_motion_action_";

    static final int PROFILE_EFFICIENT = 0;
    static final int PROFILE_BALANCED = 1;
    static final int PROFILE_SMOOTH = 2;
    static final int PROFILE_CUSTOM = 3;

    private static final long ACTION_VALID_MS = 2200L;

    private static final PathInterpolator EMPHASIZED =
            new PathInterpolator(0.20f, 0.0f, 0.0f, 1.0f);
    private static final PathInterpolator STANDARD =
            new PathInterpolator(0.20f, 0.0f, 0.20f, 1.0f);

    static boolean isEnabled(Context context) {
        return Settings.Secure.getInt(context.getContentResolver(), KEY_ENABLED, 1) != 0;
    }

    static boolean focusEnabled(Context context) {
        return Settings.Secure.getInt(context.getContentResolver(), KEY_FOCUS, 1) != 0;
    }

    static boolean glideEnabled(Context context) {
        return Settings.Secure.getInt(context.getContentResolver(), KEY_GLIDE, 1) != 0;
    }

    static boolean maximizeEnabled(Context context) {
        return Settings.Secure.getInt(context.getContentResolver(), KEY_MAXIMIZE, 1) != 0;
    }

    static int profile(Context context) {
        final int value = Settings.Secure.getInt(
                context.getContentResolver(), KEY_PROFILE, PROFILE_BALANCED);
        return Math.max(PROFILE_EFFICIENT, Math.min(PROFILE_CUSTOM, value));
    }

    static int duration(Context context, int referenceMs) {
        if (!isEnabled(context)) return 1;
        final int speed = Math.max(60, Math.min(160,
                Settings.Secure.getInt(context.getContentResolver(), KEY_SPEED, 100)));
        return Math.max(1, Math.round(referenceMs * 100f / speed));
    }

    /** Additional scale applied on top of the platform animator-duration scale. */
    static float durationScale(Context context) {
        if (!isEnabled(context) || !maximizeEnabled(context)) return 0.01f;
        final int speed = Math.max(60, Math.min(160,
                Settings.Secure.getInt(context.getContentResolver(), KEY_SPEED, 100)));
        return 100f / speed;
    }

    static boolean handlesSuppressedFreeformTaskTransition(Context context,
            @TransitionOldType int transit) {
        if (!isEnabled(context)) return false;
        return transit == TRANSIT_OLD_TASK_OPEN
                || transit == TRANSIT_OLD_TASK_CLOSE
                || transit == TRANSIT_OLD_TASK_TO_BACK
                || transit == TRANSIT_OLD_TASK_TO_FRONT;
    }

    static boolean isMotionTransit(@TransitionOldType int transit) {
        return transit == TRANSIT_OLD_TASK_OPEN
                || transit == TRANSIT_OLD_TASK_CLOSE
                || transit == TRANSIT_OLD_TASK_TO_BACK
                || transit == TRANSIT_OLD_TASK_TO_FRONT
                || transit == TRANSIT_OLD_ACTIVITY_OPEN
                || transit == TRANSIT_OLD_ACTIVITY_CLOSE;
    }

    /**
     * Creates MouklisOS motion for the active legacy transition engine.
     * Returns null when the platform's normal animation should be used.
     */
    @Nullable
    static Animation createAnimation(Context context, @TransitionOldType int transit,
            boolean enter, boolean freeform, WindowContainer container, Rect frame) {
        final Task task = taskFor(container);
        if (task == null || task.isActivityTypeHomeOrRecents()) return null;

        final int windowingMode = task.getWindowingMode();
        if (windowingMode != WINDOWING_MODE_FREEFORM
                && windowingMode != WINDOWING_MODE_FULLSCREEN) {
            return null;
        }

        if (!isEnabled(context)) {
            return staticAnimation(1);
        }

        switch (transit) {
            case TRANSIT_OLD_TASK_OPEN:
            case TRANSIT_OLD_ACTIVITY_OPEN:
                return enter ? openAnimation(context, freeform)
                        : staticAnimation(duration(context, 230));

            case TRANSIT_OLD_TASK_CLOSE:
            case TRANSIT_OLD_ACTIVITY_CLOSE:
                return !enter ? closeAnimation(context, freeform)
                        : staticAnimation(duration(context, 165));

            case TRANSIT_OLD_TASK_TO_BACK:
                if (enter) return staticAnimation(duration(context, 255));
                final String backAction = consumeAction(context, task);
                if ("close".equals(backAction)) {
                    return closeAnimation(context, freeform);
                }
                return minimizeAnimation(context, task, frame);

            case TRANSIT_OLD_TASK_TO_FRONT:
                if (!enter) return staticAnimation(duration(context, 220));
                final String frontAction = consumeAction(context, task);
                if ("restore".equals(frontAction)) {
                    return restoreAnimation(context, task, frame);
                }
                return focusEnabled(context)
                        ? focusAnimation(context, freeform)
                        : staticAnimation(1);

            default:
                return null;
        }
    }

    private static Animation openAnimation(Context context, boolean freeform) {
        final int d = duration(context, 230);
        final int p = profile(context);
        final float startScale = freeform
                ? (p == PROFILE_SMOOTH ? 0.92f : p == PROFILE_EFFICIENT ? 0.97f : 0.94f)
                : (p == PROFILE_SMOOTH ? 0.978f : p == PROFILE_EFFICIENT ? 0.992f : 0.985f);
        final float dy = dp(context, freeform
                ? (p == PROFILE_SMOOTH ? 22f : p == PROFILE_EFFICIENT ? 10f : 18f)
                : (p == PROFILE_SMOOTH ? 10f : p == PROFILE_EFFICIENT ? 4f : 8f));
        final float startAlpha = p == PROFILE_SMOOTH
                ? (freeform ? 0.25f : 0.65f)
                : p == PROFILE_EFFICIENT
                        ? (freeform ? 0.60f : 0.85f)
                        : (freeform ? 0.35f : 0.72f);

        final AnimationSet set = baseSet();
        final ScaleAnimation scale = centeredScale(startScale, 1f, d, EMPHASIZED);
        final TranslateAnimation translate = absoluteTranslate(0f, 0f, dy, 0f, d, EMPHASIZED);
        final AlphaAnimation alpha = new AlphaAnimation(startAlpha, 1f);
        alpha.setDuration(Math.max(1, Math.round(d * 0.72f)));
        alpha.setInterpolator(STANDARD);
        set.addAnimation(scale);
        set.addAnimation(translate);
        set.addAnimation(alpha);
        return set;
    }

    private static Animation focusAnimation(Context context, boolean freeform) {
        final int d = duration(context, 150);
        final int p = profile(context);
        final float startScale = p == PROFILE_SMOOTH ? 0.978f : 0.985f;
        final float dy = dp(context, freeform ? 6f : 3f);

        final AnimationSet set = baseSet();
        set.addAnimation(centeredScale(startScale, 1f, d, EMPHASIZED));
        set.addAnimation(absoluteTranslate(0f, 0f, dy, 0f, d, EMPHASIZED));
        final AlphaAnimation alpha = new AlphaAnimation(0.90f, 1f);
        alpha.setDuration(d);
        alpha.setInterpolator(STANDARD);
        set.addAnimation(alpha);
        return set;
    }

    private static Animation closeAnimation(Context context, boolean freeform) {
        final int d = duration(context, 165);
        final int p = profile(context);
        final float endScale = freeform
                ? (p == PROFILE_SMOOTH ? 0.92f : p == PROFILE_EFFICIENT ? 0.97f : 0.94f)
                : (p == PROFILE_SMOOTH ? 0.978f : p == PROFILE_EFFICIENT ? 0.992f : 0.985f);

        final AnimationSet set = baseSet();
        set.addAnimation(centeredScale(1f, endScale, d, STANDARD));
        set.addAnimation(absoluteTranslate(0f, 0f, 0f, dp(context, 8f), d, STANDARD));
        final AlphaAnimation alpha = new AlphaAnimation(1f, 0f);
        alpha.setStartOffset(Math.max(0, d / 8));
        alpha.setDuration(Math.max(1, d - alpha.getStartOffset()));
        alpha.setInterpolator(STANDARD);
        set.addAnimation(alpha);
        return set;
    }

    private static Animation minimizeAnimation(Context context, Task task, Rect bounds) {
        if (!glideEnabled(context)) {
            final int d = duration(context, 150);
            final AnimationSet set = baseSet();
            set.addAnimation(centeredScale(1f, 0.94f, d, STANDARD));
            final AlphaAnimation alpha = new AlphaAnimation(1f, 0f);
            alpha.setDuration(d);
            alpha.setInterpolator(STANDARD);
            set.addAnimation(alpha);
            return set;
        }

        final int d = duration(context, 255);
        final float targetScale = profile(context) == PROFILE_SMOOTH ? 0.06f : 0.08f;
        final Point target = readTaskbarTarget(context, task);
        final int targetX = target != null ? target.x
                : context.getResources().getDisplayMetrics().widthPixels / 2;
        final int targetY = target != null ? target.y
                : context.getResources().getDisplayMetrics().heightPixels - dp(context, 38f);
        final float dx = targetX - bounds.exactCenterX();
        final float dy = targetY - bounds.exactCenterY();

        final TaskbarGlideAnimation glide = new TaskbarGlideAnimation(
                1f, targetScale, 0f, dx, 0f, dy, 1f, 0.10f);
        glide.setDuration(d);
        glide.setInterpolator(EMPHASIZED);
        glide.setFillEnabled(true);
        glide.setFillBefore(true);
        glide.setFillAfter(true);
        glide.setZAdjustment(Animation.ZORDER_TOP);
        return glide;
    }

    private static Animation restoreAnimation(Context context, Task task, Rect bounds) {
        if (!glideEnabled(context)) return focusAnimation(context, true);

        final int d = duration(context, 230);
        final float startScale = profile(context) == PROFILE_SMOOTH ? 0.06f : 0.08f;
        final Point target = readTaskbarTarget(context, task);
        final int targetX = target != null ? target.x
                : context.getResources().getDisplayMetrics().widthPixels / 2;
        final int targetY = target != null ? target.y
                : context.getResources().getDisplayMetrics().heightPixels - dp(context, 38f);
        final float dx = targetX - bounds.exactCenterX();
        final float dy = targetY - bounds.exactCenterY();

        final TaskbarGlideAnimation glide = new TaskbarGlideAnimation(
                startScale, 1f, dx, 0f, dy, 0f, 0.16f, 1f);
        glide.setDuration(d);
        glide.setInterpolator(EMPHASIZED);
        glide.setFillEnabled(true);
        glide.setFillBefore(true);
        glide.setFillAfter(true);
        glide.setZAdjustment(Animation.ZORDER_TOP);
        return glide;
    }

    private static AnimationSet baseSet() {
        final AnimationSet set = new AnimationSet(false);
        set.setFillEnabled(true);
        set.setFillBefore(true);
        set.setFillAfter(true);
        set.setZAdjustment(Animation.ZORDER_TOP);
        return set;
    }

    private static ScaleAnimation centeredScale(float from, float to, long duration,
            android.view.animation.Interpolator interpolator) {
        final ScaleAnimation scale = new ScaleAnimation(from, to, from, to,
                Animation.RELATIVE_TO_SELF, 0.5f,
                Animation.RELATIVE_TO_SELF, 0.5f);
        scale.setDuration(duration);
        scale.setInterpolator(interpolator);
        return scale;
    }

    private static TranslateAnimation absoluteTranslate(float fromX, float toX,
            float fromY, float toY, long duration,
            android.view.animation.Interpolator interpolator) {
        final TranslateAnimation translate = new TranslateAnimation(
                Animation.ABSOLUTE, fromX, Animation.ABSOLUTE, toX,
                Animation.ABSOLUTE, fromY, Animation.ABSOLUTE, toY);
        translate.setDuration(duration);
        translate.setInterpolator(interpolator);
        return translate;
    }

    private static Animation staticAnimation(long duration) {
        final AlphaAnimation animation = new AlphaAnimation(1f, 1f);
        animation.setDuration(Math.max(1, duration));
        animation.setFillEnabled(true);
        animation.setFillBefore(true);
        animation.setFillAfter(true);
        return animation;
    }

    private static int dp(Context context, float dp) {
        return Math.round(dp * context.getResources().getDisplayMetrics().density);
    }

    @Nullable
    private static Task taskFor(WindowContainer container) {
        if (container == null) return null;
        final Task directTask = container.asTask();
        if (directTask != null) return directTask;
        final ActivityRecord activity = container.asActivityRecord();
        if (activity != null) return activity.getTask();
        final TaskFragment taskFragment = container.asTaskFragment();
        return taskFragment != null ? taskFragment.getTask() : null;
    }

    @Nullable
    private static Point readTaskbarTarget(Context context, Task task) {
        final String appId = appIdForTask(task);
        if (appId == null || appId.isEmpty()) return null;
        final String raw = Settings.Secure.getString(
                context.getContentResolver(), targetKey(appId));
        if (raw == null || raw.isEmpty()) return null;
        final String[] parts = raw.split(",");
        if (parts.length != 2) return null;
        try {
            return new Point(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    @Nullable
    private static String consumeAction(Context context, Task task) {
        final String appId = appIdForTask(task);
        if (appId == null || appId.isEmpty()) return null;
        final String key = actionKey(appId);
        final String raw = Settings.Secure.getString(context.getContentResolver(), key);
        if (raw == null || raw.isEmpty()) return null;
        Settings.Secure.putString(context.getContentResolver(), key, null);

        final String[] parts = raw.split(",");
        if (parts.length != 2) return null;
        try {
            final long timestamp = Long.parseLong(parts[1]);
            final long age = SystemClock.elapsedRealtime() - timestamp;
            return age >= 0 && age <= ACTION_VALID_MS ? parts[0] : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String targetKey(String appId) {
        return TARGET_PREFIX + Integer.toHexString(appId.hashCode());
    }

    private static String actionKey(String appId) {
        return ACTION_PREFIX + Integer.toHexString(appId.hashCode());
    }

    @Nullable
    private static String appIdForTask(Task task) {
        ComponentName component = task.realActivity;
        if (component == null) {
            final ActivityRecord top = task.getTopNonFinishingActivity();
            if (top != null) component = top.mActivityComponent;
        }
        if (component == null && task.getBaseIntent() != null) {
            component = task.getBaseIntent().getComponent();
        }
        if (component == null) return null;

        final String cls = component.getClassName();
        if ("com.moklas.moklisos.filemanager.FileManagerActivity".equals(cls)) {
            return "internal:filemanager";
        }
        if ("com.moklas.moklisos.imageviewer.ImageViewerActivity".equals(cls)) {
            return "internal:photos";
        }
        if ("com.moklas.moklisos.texteditor.TextEditorActivity".equals(cls)) {
            return "internal:texteditor";
        }
        if ("com.moklas.moklisos.settings.SettingsActivity".equals(cls)) {
            return "internal:settings";
        }
        if ("com.moklas.moklisos.store.StoreActivity".equals(cls)) {
            return "internal:store";
        }
        if ("com.moklas.moklisos.diagnostics.DiagnosticsActivity".equals(cls)) {
            return "internal:diagnostics";
        }
        if ("com.moklas.moklisos.calculator.CalculatorActivity".equals(cls)) {
            return "internal:calculator";
        }
        if ("com.moklas.moklisos.TerminalActivity".equals(cls)) {
            return "internal:terminal";
        }
        return component.getPackageName();
    }

    /** Matrix-based scale/translation so minimize and restore converge on the actual taskbar item. */
    private static final class TaskbarGlideAnimation extends Animation {
        private final float mFromScale;
        private final float mToScale;
        private final float mFromX;
        private final float mToX;
        private final float mFromY;
        private final float mToY;
        private final float mFromAlpha;
        private final float mToAlpha;
        private float mPivotX;
        private float mPivotY;

        TaskbarGlideAnimation(float fromScale, float toScale,
                float fromX, float toX, float fromY, float toY,
                float fromAlpha, float toAlpha) {
            mFromScale = fromScale;
            mToScale = toScale;
            mFromX = fromX;
            mToX = toX;
            mFromY = fromY;
            mToY = toY;
            mFromAlpha = fromAlpha;
            mToAlpha = toAlpha;
        }

        @Override
        public void initialize(int width, int height, int parentWidth, int parentHeight) {
            super.initialize(width, height, parentWidth, parentHeight);
            mPivotX = width * 0.5f;
            mPivotY = height * 0.5f;
        }

        @Override
        protected void applyTransformation(float interpolatedTime, Transformation t) {
            final float scale = lerp(mFromScale, mToScale, interpolatedTime);
            final float x = lerp(mFromX, mToX, interpolatedTime);
            final float y = lerp(mFromY, mToY, interpolatedTime);
            final Matrix matrix = t.getMatrix();
            matrix.setScale(scale, scale, mPivotX, mPivotY);
            matrix.postTranslate(x, y);
            t.setAlpha(lerp(mFromAlpha, mToAlpha, interpolatedTime));
        }
    }

    private static float lerp(float start, float end, float fraction) {
        return start + (end - start) * fraction;
    }
}
