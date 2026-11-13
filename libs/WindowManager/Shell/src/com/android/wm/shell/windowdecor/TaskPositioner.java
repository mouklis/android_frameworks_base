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

import android.annotation.IntDef;
import android.graphics.PointF;
import android.graphics.Rect;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.window.WindowContainerTransaction;

import com.android.wm.shell.ShellTaskOrganizer;
import com.android.wm.shell.common.DisplayController;

class TaskPositioner implements DragPositioningCallback {

    private static final String MOUKLIS_WORK_AREA_SETTING = "mouklis_desktop_work_area";

    @IntDef({CTRL_TYPE_UNDEFINED, CTRL_TYPE_LEFT, CTRL_TYPE_RIGHT, CTRL_TYPE_TOP, CTRL_TYPE_BOTTOM})
    @interface CtrlType {}

    static final int CTRL_TYPE_UNDEFINED = 0;
    static final int CTRL_TYPE_LEFT = 1;
    static final int CTRL_TYPE_RIGHT = 2;
    static final int CTRL_TYPE_TOP = 4;
    static final int CTRL_TYPE_BOTTOM = 8;

    private final ShellTaskOrganizer mTaskOrganizer;
    private final DisplayController mDisplayController;
    private final WindowDecoration mWindowDecoration;

    private final Rect mTempBounds = new Rect();
    private final Rect mTaskBoundsAtDragStart = new Rect();
    private final PointF mRepositionStartPoint = new PointF();
    private final Rect mRepositionTaskBounds = new Rect();
    private boolean mHasMoved = false;

    private static final long MOUKLIS_UNSNAP_ANIMATION_MS = 140L;
    private final Rect mMouklisUnsnapFrom = new Rect();
    private final Rect mMouklisUnsnapTo = new Rect();
    private boolean mMouklisUnsnapAnimating;
    private long mMouklisUnsnapAnimationStart;

    private int mCtrlType;
    private DragStartListener mDragStartListener;

    TaskPositioner(ShellTaskOrganizer taskOrganizer, WindowDecoration windowDecoration,
            DisplayController displayController) {
        this(taskOrganizer, windowDecoration, displayController, dragStartListener -> {});
    }

    TaskPositioner(ShellTaskOrganizer taskOrganizer, WindowDecoration windowDecoration,
            DisplayController displayController, DragStartListener dragStartListener) {
        mTaskOrganizer = taskOrganizer;
        mWindowDecoration = windowDecoration;
        mDisplayController = displayController;
        mDragStartListener = dragStartListener;
        MouklisSnapController.register(windowDecoration);
    }

    @Override
    public void onDragPositioningStart(int ctrlType, float x, float y) {
        mHasMoved = false;
        mMouklisUnsnapAnimating = false;
        mMouklisUnsnapFrom.setEmpty();
        mMouklisUnsnapTo.setEmpty();

        mDragStartListener.onDragStart(mWindowDecoration.mTaskInfo.taskId);
        mCtrlType = ctrlType;

        mTaskBoundsAtDragStart.set(
                mWindowDecoration.mTaskInfo.configuration.windowConfiguration.getBounds());
        MouklisSnapController.onDragStart(mWindowDecoration, mTaskBoundsAtDragStart);
        mRepositionStartPoint.set(x, y);
    }

    @Override
    public void onDragPositioningMove(float x, float y) {
        // A real drag of an already-snapped window first restores the pre-snap size under the
        // pointer.  Clicking the caption alone does not unsnap because this runs only after the
        // DragDetector has crossed its movement threshold.
        if (!mHasMoved && mCtrlType == CTRL_TYPE_UNDEFINED) {
            final Rect restored = MouklisSnapController.consumeUnsnapBounds(
                    mWindowDecoration, mRepositionStartPoint.x, mRepositionStartPoint.y);
            if (restored != null) {
                mMouklisUnsnapFrom.set(mTaskBoundsAtDragStart);
                mMouklisUnsnapTo.set(restored);
                mMouklisUnsnapAnimating = true;
                mMouklisUnsnapAnimationStart = SystemClock.uptimeMillis();
            }
        }

        if (mMouklisUnsnapAnimating) {
            final float raw = Math.min(1f,
                    (SystemClock.uptimeMillis() - mMouklisUnsnapAnimationStart)
                            / (float) MOUKLIS_UNSNAP_ANIMATION_MS);
            final float eased = 1f - (1f - raw) * (1f - raw) * (1f - raw);
            setInterpolatedRect(mTaskBoundsAtDragStart,
                    mMouklisUnsnapFrom, mMouklisUnsnapTo, eased);
            if (raw >= 1f) {
                mMouklisUnsnapAnimating = false;
                mTaskBoundsAtDragStart.set(mMouklisUnsnapTo);
            }
        }

        final WindowContainerTransaction wct = new WindowContainerTransaction();
        if (changeBounds(wct, x, y)) {
            // The task is being resized, send the |dragResizing| hint to core with the first
            // bounds-change wct.
            if (!mHasMoved && mCtrlType != CTRL_TYPE_UNDEFINED) {
                // This is the first bounds change since drag resize operation started.
                wct.setDragResizing(mWindowDecoration.mTaskInfo.token, true /* dragResizing */);
            }
            mTaskOrganizer.applyTransaction(wct);
            mHasMoved = true;
        }

        if (mCtrlType == CTRL_TYPE_UNDEFINED) {
            MouklisSnapController.onDragMove(mWindowDecoration, x, y);
        }
    }

    @Override
    public void onDragPositioningEnd(float x, float y) {
        final boolean snapped = mCtrlType == CTRL_TYPE_UNDEFINED
                && MouklisSnapController.onDragEnd(mWindowDecoration, x, y);

        // |mHasMoved| being false means there is no real change to the task bounds in WM core, so
        // we don't need a WCT to finish it.  A successful Mouklis snap already applied the final
        // bounds, so do not overwrite them with the ordinary drag destination.
        if (mHasMoved && !snapped) {
            final WindowContainerTransaction wct = new WindowContainerTransaction();
            wct.setDragResizing(mWindowDecoration.mTaskInfo.token, false /* dragResizing */);
            changeBounds(wct, x, y);
            mTaskOrganizer.applyTransaction(wct);
        }

        mCtrlType = CTRL_TYPE_UNDEFINED;
        mTaskBoundsAtDragStart.setEmpty();
        mRepositionStartPoint.set(0, 0);
        mHasMoved = false;
        mMouklisUnsnapAnimating = false;
        mMouklisUnsnapFrom.setEmpty();
        mMouklisUnsnapTo.setEmpty();
    }

    private static void setInterpolatedRect(Rect out, Rect from, Rect to, float t) {
        out.set(
                Math.round(from.left + (to.left - from.left) * t),
                Math.round(from.top + (to.top - from.top) * t),
                Math.round(from.right + (to.right - from.right) * t),
                Math.round(from.bottom + (to.bottom - from.bottom) * t));
    }

    private boolean changeBounds(WindowContainerTransaction wct, float x, float y) {
        // |mRepositionTaskBounds| is the bounds last reported if |mHasMoved| is true. If it's not
        // true, we can compare it against |mTaskBoundsAtDragStart|.
        final int oldLeft = mHasMoved ? mRepositionTaskBounds.left : mTaskBoundsAtDragStart.left;
        final int oldTop = mHasMoved ? mRepositionTaskBounds.top : mTaskBoundsAtDragStart.top;
        final int oldRight = mHasMoved ? mRepositionTaskBounds.right : mTaskBoundsAtDragStart.right;
        final int oldBottom =
                mHasMoved ? mRepositionTaskBounds.bottom : mTaskBoundsAtDragStart.bottom;

        final float deltaX = x - mRepositionStartPoint.x;
        final float deltaY = y - mRepositionStartPoint.y;
        mRepositionTaskBounds.set(mTaskBoundsAtDragStart);

        final Rect stableBounds = mTempBounds;
        // Make sure the new resizing destination in any direction falls within the stable bounds.
        // If not, set the bounds back to the old location that was valid to avoid conflicts with
        // some regions such as the gesture area.
        mDisplayController.getDisplayLayout(mWindowDecoration.mDisplay.getDisplayId())
                .getStableBounds(stableBounds);
        applyMouklisWorkArea(stableBounds);
        if ((mCtrlType & CTRL_TYPE_LEFT) != 0) {
            final int candidateLeft = mRepositionTaskBounds.left + (int) deltaX;
            mRepositionTaskBounds.left = (candidateLeft > stableBounds.left)
                    ? candidateLeft : oldLeft;
        }
        if ((mCtrlType & CTRL_TYPE_RIGHT) != 0) {
            final int candidateRight = mRepositionTaskBounds.right + (int) deltaX;
            mRepositionTaskBounds.right = (candidateRight < stableBounds.right)
                    ? candidateRight : oldRight;
        }
        if ((mCtrlType & CTRL_TYPE_TOP) != 0) {
            final int candidateTop = mRepositionTaskBounds.top + (int) deltaY;
            mRepositionTaskBounds.top = Math.max(candidateTop, stableBounds.top);
        }
        if ((mCtrlType & CTRL_TYPE_BOTTOM) != 0) {
            final int candidateBottom = mRepositionTaskBounds.bottom + (int) deltaY;
            mRepositionTaskBounds.bottom = Math.min(candidateBottom, stableBounds.bottom);
        }
        if (mCtrlType == CTRL_TYPE_UNDEFINED) {
            mRepositionTaskBounds.offset((int) deltaX, (int) deltaY);

            // MouklisOS hard wall: moving a freeform task may touch the bars, never pass under them.
            final int taskHeight = mRepositionTaskBounds.height();
            if (taskHeight <= stableBounds.height()) {
                if (mRepositionTaskBounds.top < stableBounds.top) {
                    mRepositionTaskBounds.offset(0, stableBounds.top - mRepositionTaskBounds.top);
                }
                if (mRepositionTaskBounds.bottom > stableBounds.bottom) {
                    mRepositionTaskBounds.offset(0, stableBounds.bottom - mRepositionTaskBounds.bottom);
                }
            } else {
                mRepositionTaskBounds.offsetTo(mRepositionTaskBounds.left, stableBounds.top);
            }
        }

        // If width or height are negative or less than the minimum width or height, revert the
        // respective bounds to use previous bound dimensions.
        if (mRepositionTaskBounds.width() < getMinWidth()) {
            mRepositionTaskBounds.right = oldRight;
            mRepositionTaskBounds.left = oldLeft;
        }
        if (mRepositionTaskBounds.height() < getMinHeight()) {
            mRepositionTaskBounds.top = oldTop;
            mRepositionTaskBounds.bottom = oldBottom;
        }
        // If there are no changes to the bounds after checking new bounds against minimum width
        // and height, do not set bounds and return false
        if (oldLeft == mRepositionTaskBounds.left && oldTop == mRepositionTaskBounds.top
                && oldRight == mRepositionTaskBounds.right
                && oldBottom == mRepositionTaskBounds.bottom) {
            return false;
        }

        wct.setBounds(mWindowDecoration.mTaskInfo.token, mRepositionTaskBounds);
        return true;
    }

    private void applyMouklisWorkArea(Rect bounds) {
        final String raw = Settings.Global.getString(
                mWindowDecoration.mContext.getContentResolver(), MOUKLIS_WORK_AREA_SETTING);
        if (raw == null) return;

        final String[] parts = raw.split(",", -1);
        if (parts.length != 2) return;

        try {
            final int top = Integer.parseInt(parts[0].trim());
            final int bottom = Integer.parseInt(parts[1].trim());
            if (top < 0 || bottom < 0 || top > 4096 || bottom > 4096) return;

            final com.android.wm.shell.common.DisplayLayout displayLayout =
                    mDisplayController.getDisplayLayout(mWindowDecoration.mDisplay.getDisplayId());
            final int height = displayLayout.height();
            if (top + bottom >= height) return;

            // Keep Android's left/right stable boundaries, but Mouklis owns the desktop top/bottom.
            bounds.top = top;
            bounds.bottom = height - bottom;
        } catch (NumberFormatException ignored) {
        }
    }

    private float getMinWidth() {
        return mWindowDecoration.mTaskInfo.minWidth < 0 ? getDefaultMinSize()
                : mWindowDecoration.mTaskInfo.minWidth;
    }

    private float getMinHeight() {
        return mWindowDecoration.mTaskInfo.minHeight < 0 ? getDefaultMinSize()
                : mWindowDecoration.mTaskInfo.minHeight;
    }

    private float getDefaultMinSize() {
        float density =  mDisplayController.getDisplayLayout(mWindowDecoration.mTaskInfo.displayId)
                .densityDpi() * DisplayMetrics.DENSITY_DEFAULT_SCALE;
        return mWindowDecoration.mTaskInfo.defaultMinSize * density;
    }

    interface DragStartListener {
        /**
         * Inform the implementing class that a drag resize has started
         * @param taskId id of this positioner's {@link WindowDecoration}
         */
        void onDragStart(int taskId);
    }
}
