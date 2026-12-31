package dev.zlink;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.widget.ImageView;

/** Fit the decoded preview initially. Keep the point under the fingers fixed during zoom. */
final class PhotoViewer extends ImageView {
    private final Matrix transform = new Matrix();
    private final GestureDetector drag;
    private final ScaleGestureDetector pinch;
    private float zoom = 1f, left, top, fit;
    private final int width, height;

    PhotoViewer(Context context, Bitmap image) {
        super(context);
        setBackgroundColor(0xff090a09);
        setScaleType(ScaleType.MATRIX);
        setImageBitmap(image);
        width = getDrawable().getIntrinsicWidth();
        height = getDrawable().getIntrinsicHeight();
        pinch = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector detector) {
                zoomAt(zoom * detector.getScaleFactor(), detector.getFocusX(), detector.getFocusY());
                return true;
            }
        });
        pinch.setQuickScaleEnabled(false);
        drag = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent event) { return true; }
            @Override public boolean onDoubleTap(MotionEvent event) {
                zoomAt(zoom > 1.01f ? 1f : 2.5f, event.getX(), event.getY());
                return true;
            }
            @Override public boolean onScroll(MotionEvent first, MotionEvent current, float dx, float dy) {
                if (zoom > 1 && !pinch.isInProgress() && current.getPointerCount() == 1) {
                    left -= dx;
                    top -= dy;
                    drawImage();
                }
                return true;
            }
        });
    }

    private void zoomAt(float target, float x, float y) {
        float next = Math.max(1f, Math.min(6f, target));
        left = x - (x - left) * next / zoom;
        top = y - (y - top) * next / zoom;
        zoom = next;
        drawImage();
    }

    private static float bound(float offset, float space) {
        return space >= 0 ? space / 2 : Math.min(0f, Math.max(space, offset));
    }

    private void drawImage() {
        float scale = fit * zoom;
        left = bound(left, getWidth() - width * scale);
        top = bound(top, getHeight() - height * scale);
        transform.setScale(scale, scale);
        transform.postTranslate(left, top);
        setImageMatrix(transform);
    }

    @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        super.onSizeChanged(w, h, oldW, oldH);
        fit = Math.min((float)w / width, (float)h / height);
        zoom = 1f;
        drawImage();
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        pinch.onTouchEvent(event);
        drag.onTouchEvent(event);
        return true;
    }
}
