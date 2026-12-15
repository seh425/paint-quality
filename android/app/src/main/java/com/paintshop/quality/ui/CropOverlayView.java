package com.paintshop.quality.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.Nullable;

/**
 * Crop selector: drag inside to move; drag any of the four corner handles to
 * resize.
 */
public class CropOverlayView extends View {

    private static final int MODE_NONE = 0;
    private static final int MODE_MOVE = 1;
    private static final int MODE_RESIZE_TL = 2;
    private static final int MODE_RESIZE_TR = 3;
    private static final int MODE_RESIZE_BL = 4;
    private static final int MODE_RESIZE_BR = 5;

    private final Paint dimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint handlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF imageRect = new RectF();
    private final RectF cropRect = new RectF();
    private float lastX;
    private float lastY;
    private int mode = MODE_NONE;
    private float handleRadius;
    private boolean userAdjusted;

    public CropOverlayView(Context context) {
        this(context, null);
    }

    public CropOverlayView(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        dimPaint.setColor(0x99000000);
        borderPaint.setColor(Color.WHITE);
        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(dp(2));
        gridPaint.setColor(0x66FFFFFF);
        gridPaint.setStyle(Paint.Style.STROKE);
        gridPaint.setStrokeWidth(dp(1));
        handlePaint.setColor(Color.WHITE);
        handlePaint.setStyle(Paint.Style.FILL);
        handleRadius = dp(11);
    }

    public void setImageRect(RectF rect) {
        RectF previous = new RectF(imageRect);
        imageRect.set(rect);
        if (cropRect.isEmpty()) {
            float insetX = rect.width() * 0.15f;
            float insetY = rect.height() * 0.20f;
            cropRect.set(rect.left + insetX, rect.top + insetY,
                    rect.right - insetX, rect.bottom - insetY);
        } else if (!previous.isEmpty()
                && previous.width() > 0 && previous.height() > 0) {
            // 图片区域因布局变化而缩放时，按同一比例把选择框映射过去，
            // 保证点“识别”前后选择框在图片上的位置和大小完全不变。
            float scaleX = rect.width() / previous.width();
            float scaleY = rect.height() / previous.height();
            cropRect.set(
                    rect.left + (cropRect.left - previous.left) * scaleX,
                    rect.top + (cropRect.top - previous.top) * scaleY,
                    rect.left + (cropRect.right - previous.left) * scaleX,
                    rect.top + (cropRect.bottom - previous.top) * scaleY);
            clampCrop();
        } else {
            clampCrop();
        }
        invalidate();
    }

    public void setCropRect(RectF rect) {
        cropRect.set(rect);
        clampCrop();
        invalidate();
    }

    /** 换新照片时重置选择框，回到默认位置 */
    public void resetSelection() {
        cropRect.setEmpty();
        userAdjusted = false;
        invalidate();
    }

    public boolean hasUserAdjusted() {
        return userAdjusted;
    }

    public RectF getCropRect() {
        return new RectF(cropRect);
    }

    public RectF getImageRect() {
        return new RectF(imageRect);
    }

    public boolean hasSelection() {
        return !cropRect.isEmpty();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (imageRect.isEmpty() || cropRect.isEmpty()) {
            return;
        }
        canvas.drawRect(0, 0, getWidth(), cropRect.top, dimPaint);
        canvas.drawRect(0, cropRect.bottom, getWidth(), getHeight(), dimPaint);
        canvas.drawRect(0, cropRect.top, cropRect.left, cropRect.bottom, dimPaint);
        canvas.drawRect(cropRect.right, cropRect.top, getWidth(), cropRect.bottom, dimPaint);

        canvas.drawRect(cropRect, borderPaint);
        canvas.drawLine(cropRect.left + cropRect.width() / 3f, cropRect.top,
                cropRect.left + cropRect.width() / 3f, cropRect.bottom, gridPaint);
        canvas.drawLine(cropRect.left + cropRect.width() * 2f / 3f, cropRect.top,
                cropRect.left + cropRect.width() * 2f / 3f, cropRect.bottom, gridPaint);
        canvas.drawLine(cropRect.left, cropRect.top + cropRect.height() / 3f,
                cropRect.right, cropRect.top + cropRect.height() / 3f, gridPaint);
        canvas.drawLine(cropRect.left, cropRect.top + cropRect.height() * 2f / 3f,
                cropRect.right, cropRect.top + cropRect.height() * 2f / 3f, gridPaint);

        canvas.drawCircle(cropRect.left, cropRect.top, handleRadius, handlePaint);
        canvas.drawCircle(cropRect.right, cropRect.top, handleRadius, handlePaint);
        canvas.drawCircle(cropRect.left, cropRect.bottom, handleRadius, handlePaint);
        canvas.drawCircle(cropRect.right, cropRect.bottom, handleRadius, handlePaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (imageRect.isEmpty()) {
            return false;
        }
        float x = event.getX();
        float y = event.getY();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mode = hitTest(x, y);
                lastX = x;
                lastY = y;
                return mode != MODE_NONE;
            case MotionEvent.ACTION_MOVE:
                if (mode == MODE_NONE) {
                    return false;
                }
                userAdjusted = true;
                float dx = x - lastX;
                float dy = y - lastY;
                if (mode == MODE_MOVE) {
                    cropRect.offset(dx, dy);
                    clampCrop();
                } else {
                    resize(mode, x, y);
                }
                lastX = x;
                lastY = y;
                invalidate();
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                mode = MODE_NONE;
                return true;
            default:
                return false;
        }
    }

    private int hitTest(float x, float y) {
        float hit = handleRadius * 2.5f;
        if (distance(x, y, cropRect.left, cropRect.top) <= hit) {
            return MODE_RESIZE_TL;
        }
        if (distance(x, y, cropRect.right, cropRect.top) <= hit) {
            return MODE_RESIZE_TR;
        }
        if (distance(x, y, cropRect.left, cropRect.bottom) <= hit) {
            return MODE_RESIZE_BL;
        }
        if (distance(x, y, cropRect.right, cropRect.bottom) <= hit) {
            return MODE_RESIZE_BR;
        }
        if (cropRect.contains(x, y)) {
            return MODE_MOVE;
        }
        return MODE_NONE;
    }

    private void resize(int mode, float x, float y) {
        float minWidth = dp(48);
        float minHeight = dp(30);
        float left = cropRect.left;
        float top = cropRect.top;
        float right = cropRect.right;
        float bottom = cropRect.bottom;
        switch (mode) {
            case MODE_RESIZE_TL:
                left = Math.min(right - minWidth, Math.max(imageRect.left, x));
                top = Math.min(bottom - minHeight, Math.max(imageRect.top, y));
                break;
            case MODE_RESIZE_TR:
                right = Math.max(left + minWidth, Math.min(imageRect.right, x));
                top = Math.min(bottom - minHeight, Math.max(imageRect.top, y));
                break;
            case MODE_RESIZE_BL:
                left = Math.min(right - minWidth, Math.max(imageRect.left, x));
                bottom = Math.max(top + minHeight, Math.min(imageRect.bottom, y));
                break;
            case MODE_RESIZE_BR:
                right = Math.max(left + minWidth, Math.min(imageRect.right, x));
                bottom = Math.max(top + minHeight, Math.min(imageRect.bottom, y));
                break;
            default:
                break;
        }
        cropRect.set(left, top, right, bottom);
    }

    private void clampCrop() {
        if (cropRect.width() > imageRect.width()) {
            cropRect.right = cropRect.left + imageRect.width();
        }
        if (cropRect.height() > imageRect.height()) {
            cropRect.bottom = cropRect.top + imageRect.height();
        }
        if (cropRect.left < imageRect.left) {
            cropRect.offset(imageRect.left - cropRect.left, 0);
        }
        if (cropRect.top < imageRect.top) {
            cropRect.offset(0, imageRect.top - cropRect.top);
        }
        if (cropRect.right > imageRect.right) {
            cropRect.offset(imageRect.right - cropRect.right, 0);
        }
        if (cropRect.bottom > imageRect.bottom) {
            cropRect.offset(0, imageRect.bottom - cropRect.bottom);
        }
    }

    private float distance(float x1, float y1, float x2, float y2) {
        float dx = x1 - x2;
        float dy = y1 - y2;
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }
}
