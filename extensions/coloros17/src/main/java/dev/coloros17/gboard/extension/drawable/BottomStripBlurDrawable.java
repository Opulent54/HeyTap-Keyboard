package dev.coloros17.gboard.extension.drawable;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;

/**
 * Background drawable that renders a seamless blurred + tinted strip strictly across the bottom
 * region {@code [0, stripTop, width, height]} of InputView or DecorView, leaving everything
 * above the keyboard completely untouched and transparent.
 *
 * <p>Implements {@link Drawable.Callback} so Android 12-14 {@code BackgroundBlurDrawable}
 * invalidations propagate properly to {@code ViewRootImpl}, and avoids wrapping
 * {@code blurLayer.draw(canvas)} in an extra {@code clipRect} so {@code RenderNode} blur regions
 * stay registered cleanly across IME resizes and layout passes.
 */
public final class BottomStripBlurDrawable extends Drawable implements Drawable.Callback {
    private final Drawable originalBackground;
    private final Drawable blurLayer;
    private final ColorDrawable tintLayer;
    private final Rect stripBounds = new Rect();
    private int stripTopPx = -1;
    private boolean blurFailed;

    public BottomStripBlurDrawable(
            Drawable originalBackground,
            Drawable blurLayer,
            ColorDrawable tintLayer) {
        this.originalBackground = originalBackground;
        this.blurLayer = blurLayer;
        this.tintLayer = tintLayer;
        if (this.originalBackground != null) {
            this.originalBackground.setCallback(this);
        }
        if (this.blurLayer != null) {
            this.blurLayer.setCallback(this);
        }
        if (this.tintLayer != null) {
            this.tintLayer.setCallback(this);
        }
    }

    public Drawable getOriginalBackground() {
        return originalBackground;
    }

    public Drawable getBlurLayer() {
        return blurLayer;
    }

    public ColorDrawable getTintLayer() {
        return tintLayer;
    }

    public int getStripTopPx() {
        return stripTopPx;
    }

    public boolean hasBlur() {
        return blurLayer != null && !blurFailed;
    }

    public void updateStrip(int stripTop, int width, int height, int tintColor) {
        int clampedTop = Math.max(0, Math.min(height, stripTop));
        boolean changed = (stripTopPx != clampedTop)
                || stripBounds.width() != width
                || stripBounds.bottom != height
                || stripBounds.top != clampedTop
                || (tintLayer != null && tintLayer.getColor() != tintColor);
        if (!changed) return;

        stripTopPx = clampedTop;
        stripBounds.set(0, clampedTop, width, height);
        if (blurLayer != null) {
            blurLayer.setBounds(stripBounds);
            blurLayer.setVisible(true, false);
        }
        if (tintLayer != null) {
            tintLayer.setColor(tintColor);
            tintLayer.setBounds(stripBounds);
        }
        invalidateSelf();
    }

    @Override
    protected void onBoundsChange(Rect bounds) {
        super.onBoundsChange(bounds);
        if (originalBackground != null) {
            originalBackground.setBounds(bounds);
        }
        if (stripTopPx >= 0 && bounds.height() > stripTopPx) {
            stripBounds.set(bounds.left, Math.min(bounds.bottom, bounds.top + stripTopPx), bounds.right, bounds.bottom);
            if (blurLayer != null) {
                blurLayer.setBounds(stripBounds);
            }
            if (tintLayer != null) {
                tintLayer.setBounds(stripBounds);
            }
        }
    }

    @Override
    public void draw(Canvas canvas) {
        if (originalBackground != null) {
            originalBackground.draw(canvas);
        }
        if (stripBounds.isEmpty() || stripBounds.bottom <= stripBounds.top) {
            return;
        }
        if (blurLayer != null && !blurFailed && canvas.isHardwareAccelerated()) {
            try {
                blurLayer.draw(canvas);
            } catch (Throwable ignored) {
                // Fail locally to the tint layer without poisoning global panel blur.
                blurFailed = true;
            }
        }
        if (tintLayer != null) {
            int saved = canvas.save();
            try {
                canvas.clipRect(stripBounds);
                tintLayer.draw(canvas);
            } finally {
                canvas.restoreToCount(saved);
            }
        }
    }

    @Override
    public boolean setVisible(boolean visible, boolean restart) {
        boolean changed = super.setVisible(visible, restart);
        if (originalBackground != null) {
            changed |= originalBackground.setVisible(visible, restart);
        }
        if (blurLayer != null) {
            changed |= blurLayer.setVisible(visible, restart);
        }
        if (tintLayer != null) {
            changed |= tintLayer.setVisible(visible, restart);
        }
        return changed;
    }

    @Override
    public void setAlpha(int alpha) {
        if (tintLayer != null) {
            tintLayer.setAlpha(alpha);
        }
        invalidateSelf();
    }

    @Override
    public void setColorFilter(ColorFilter colorFilter) {
        if (tintLayer != null) {
            tintLayer.setColorFilter(colorFilter);
        }
        invalidateSelf();
    }

    @Override
    @SuppressWarnings("deprecation")
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }

    @Override
    public void invalidateDrawable(Drawable who) {
        invalidateSelf();
    }

    @Override
    public void scheduleDrawable(Drawable who, Runnable what, long when) {
        scheduleSelf(what, when);
    }

    @Override
    public void unscheduleDrawable(Drawable who, Runnable what) {
        unscheduleSelf(what);
    }
}
