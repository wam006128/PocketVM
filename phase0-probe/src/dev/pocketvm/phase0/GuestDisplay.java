package dev.pocketvm.phase0;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.util.SparseBooleanArray;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewParent;

/** Renders guest frames and captures one absolute pointer. Call its methods on the UI thread. */
public final class GuestDisplay extends View {
    private static final int MAX_ABSOLUTE = 32767;
    private static final int NO_POINTER = -1;

    public interface Listener {
        /** Coordinates use QMP's 0..32767 axes. Move events keep pressed true. */
        void onPointer(int x, int y, boolean pressed);

        /** Return false for an Android key the guest controller does not support. */
        boolean onGuestKey(int androidKeyCode, boolean down);
    }

    private final Paint framePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final RectF drawingRect = new RectF();
    private final SparseBooleanArray heldKeys = new SparseBooleanArray();
    private final float touchSlopSquared;
    private Bitmap frame;
    private Listener listener;
    private int pointerId = NO_POINTER;
    private boolean gestureClaimed;
    private boolean moved;
    private float downX;
    private float downY;
    private int lastX;
    private int lastY;

    public GuestDisplay(Context context) {
        super(context);
        int touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        touchSlopSquared = touchSlop * (float) touchSlop;
        setFocusable(true);
        setFocusableInTouchMode(true);
        setClickable(true);
    }

    public void setListener(Listener listener) {
        releaseInput();
        this.listener = listener;
    }

    /** Takes a frame reference. The caller must not mutate or recycle it while displayed. */
    public void setFrame(Bitmap bitmap) {
        if (!usable(bitmap) || (usable(frame)
                && (bitmap.getWidth() != frame.getWidth() || bitmap.getHeight() != frame.getHeight()))) {
            releaseInput();
        }
        frame = bitmap;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawColor(Color.BLACK);
        updateDrawingRect();
        if (!drawingRect.isEmpty()) {
            canvas.drawBitmap(frame, null, drawingRect, framePaint);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            return beginGesture(event);
        }
        if (!gestureClaimed) {
            return false;
        }
        if (action == MotionEvent.ACTION_CANCEL) {
            endGesture();
            return true;
        }

        int index = event.findPointerIndex(pointerId);
        if (index >= 0) {
            if (action == MotionEvent.ACTION_MOVE) {
                updatePointer(event.getX(index), event.getY(index), false);
            } else if (action == MotionEvent.ACTION_UP
                    || (action == MotionEvent.ACTION_POINTER_UP && event.getActionIndex() == index)) {
                updatePointer(event.getX(index), event.getY(index), true);
                if (!moved && action == MotionEvent.ACTION_UP) {
                    performClick();
                }
            }
        } else if (pointerId != NO_POINTER) {
            releasePointer();
        }
        if (action == MotionEvent.ACTION_UP) {
            endGesture();
        }
        return true;
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (heldKeys.get(keyCode)) {
            return true;
        }
        if (usable(frame) && listener != null && listener.onGuestKey(keyCode, true)) {
            heldKeys.put(keyCode, true);
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (heldKeys.get(keyCode)) {
            heldKeys.delete(keyCode);
            if (listener != null) {
                listener.onGuestKey(keyCode, false);
            }
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    @Override
    protected void onFocusChanged(boolean focused, int direction, Rect previousRect) {
        super.onFocusChanged(focused, direction, previousRect);
        if (!focused) {
            releaseInput();
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (!hasWindowFocus) {
            releaseInput();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        releaseInput();
        super.onDetachedFromWindow();
    }

    private boolean beginGesture(MotionEvent event) {
        endGesture();
        updateDrawingRect();
        float x = event.getX();
        float y = event.getY();
        if (listener == null || !drawingRect.contains(x, y)) {
            return false;
        }
        requestFocus();
        pointerId = event.getPointerId(0);
        gestureClaimed = true;
        moved = false;
        downX = x;
        downY = y;
        lastX = absolute(x, drawingRect.left, drawingRect.right);
        lastY = absolute(y, drawingRect.top, drawingRect.bottom);
        ViewParent parent = getParent();
        if (parent != null) {
            parent.requestDisallowInterceptTouchEvent(true);
        }
        listener.onPointer(lastX, lastY, true);
        return true;
    }

    private void updatePointer(float x, float y, boolean release) {
        float dx = x - downX;
        float dy = y - downY;
        moved |= dx * dx + dy * dy > touchSlopSquared;
        updateDrawingRect();
        if (!drawingRect.isEmpty()) {
            int mappedX = absolute(x, drawingRect.left, drawingRect.right);
            int mappedY = absolute(y, drawingRect.top, drawingRect.bottom);
            if (mappedX != lastX || mappedY != lastY) {
                lastX = mappedX;
                lastY = mappedY;
                if (!release) {
                    listener.onPointer(lastX, lastY, true);
                }
            }
        }
        if (release) {
            releasePointer();
        }
    }

    private void releasePointer() {
        if (pointerId != NO_POINTER) {
            pointerId = NO_POINTER;
            if (listener != null) {
                listener.onPointer(lastX, lastY, false);
            }
        }
    }

    private void endGesture() {
        releasePointer();
        if (gestureClaimed) {
            gestureClaimed = false;
            ViewParent parent = getParent();
            if (parent != null) {
                parent.requestDisallowInterceptTouchEvent(false);
            }
        }
    }

    void releaseInput() {
        endGesture();
        if (listener != null) {
            for (int i = 0; i < heldKeys.size(); i++) {
                listener.onGuestKey(heldKeys.keyAt(i), false);
            }
        }
        heldKeys.clear();
    }

    private void updateDrawingRect() {
        int width = getWidth() - getPaddingLeft() - getPaddingRight();
        int height = getHeight() - getPaddingTop() - getPaddingBottom();
        if (!usable(frame) || width <= 0 || height <= 0) {
            drawingRect.setEmpty();
            return;
        }
        float scale = Math.min(width / (float) frame.getWidth(), height / (float) frame.getHeight());
        float scaledWidth = frame.getWidth() * scale;
        float scaledHeight = frame.getHeight() * scale;
        float left = getPaddingLeft() + (width - scaledWidth) / 2;
        float top = getPaddingTop() + (height - scaledHeight) / 2;
        drawingRect.set(left, top, left + scaledWidth, top + scaledHeight);
    }

    private static int absolute(float value, float start, float end) {
        float fraction = (value - start) / (end - start);
        return Math.round(MAX_ABSOLUTE * Math.max(0, Math.min(fraction, 1)));
    }

    private static boolean usable(Bitmap bitmap) {
        return bitmap != null && !bitmap.isRecycled();
    }
}
