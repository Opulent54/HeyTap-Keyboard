package dev.coloros17.gboard.extension.drawable;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RecordingCanvas;
import android.graphics.Rect;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;

import java.lang.ref.WeakReference;

/**
 * Overlay drawable that renders a ColorOS 17 / iOS-style progressive frosted blur at the top
 * and bottom edges of vertically scrollable panels (Emoji, Stickers, GIFs, Clipboard, etc.).
 *
 * <p>On Android 12+ (API 31+), captures only the children intersecting each edge band into a
 * 2-tier stepped {@link RenderNode} blur masked with {@link PorterDuff.Mode#DST_IN} linear alpha
 * ramps so content softens progressively toward the edge without full-list redraw overhead.
 * Falls back gracefully to a smooth feathered glass-tint scrim on older APIs or software canvases.
 */
public final class ScrollEdgeBlurDrawable extends Drawable {
    private static final float BAND_SOFT_DP = 40f;
    private static final float BAND_STRONG_DP = 24f;
    private static final float BLUR_SOFT_DP = 7.5f;
    private static final float BLUR_STRONG_DP = 20f;
    private static final float MAX_BAND_HEIGHT_FRACTION = 0.36f;

    private final WeakReference<ViewGroup> hostRef;
    private final float density;

    private final Paint maskPaintTopSoft = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint maskPaintTopStrong = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint maskPaintBotSoft = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint maskPaintBotStrong = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tintPaintTop = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tintPaintBot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint alphaPaint = new Paint();

    // API 31+ progressive RenderNode bands (lazily allocated)
    private Object topSoftNodeObj;
    private Object topStrongNodeObj;
    private Object botSoftNodeObj;
    private Object botStrongNodeObj;
    private Object softEffectObj;
    private Object strongEffectObj;
    private float cachedSoftSigma = -1f;
    private float cachedStrongSigma = -1f;

    private int cachedW = -1;
    private int cachedH = -1;
    private int cachedTopSoftBand = -1;
    private int cachedTopStrongBand = -1;
    private int cachedBotSoftBand = -1;
    private int cachedBotStrongBand = -1;
    private int tintColor = 0;
    private int cachedTintColor = 0;
    private boolean cachedUsedRenderNode;

    private float customTopBandPx;
    private float customBottomBandPx;
    private float topStrength;
    private float bottomStrength;
    private int topClipPx;
    private boolean suppressTopBlur;
    private boolean blurEnabled = true;
    private boolean capturing;
    private boolean renderNodeFailed;

    public ScrollEdgeBlurDrawable(ViewGroup host, float density) {
        this.hostRef = new WeakReference<>(host);
        this.density = density;

        PorterDuffXfermode dstIn = new PorterDuffXfermode(PorterDuff.Mode.DST_IN);
        maskPaintTopSoft.setXfermode(dstIn);
        maskPaintTopStrong.setXfermode(dstIn);
        maskPaintBotSoft.setXfermode(dstIn);
        maskPaintBotStrong.setXfermode(dstIn);
    }

    public void setStyle(int panelFillArgb, boolean enableBlur) {
        this.blurEnabled = enableBlur;
        if (this.tintColor != panelFillArgb) {
            this.tintColor = panelFillArgb;
            this.cachedTintColor = 0; // force shader refresh
        }
    }

    /**
     * Sets custom top/bottom progressive blur band heights in pixels (pass {@code <= 0} to use
     * the default edge height). Used when a floating header or bottom navigation bar overlaps the
     * scrollable view so the blur spans the full floating row cleanly.
     */
    public void setBandHeights(float topBandPx, float bottomBandPx) {
        float t = Math.max(0f, topBandPx);
        float b = Math.max(0f, bottomBandPx);
        if (Math.abs(t - customTopBandPx) > 1f || Math.abs(b - customBottomBandPx) > 1f) {
            customTopBandPx = t;
            customBottomBandPx = b;
            cachedTopSoftBand = -1;
            cachedBotSoftBand = -1;
            invalidateSelf();
        }
    }

    /**
     * Enforces an explicit top clip inside this overlay drawable and optionally suppresses the
     * top progressive blur band while a collapsible Emoji Kitchen AppBarLayout is visible above
     * the scrollable list.
     */
    public void setTopClip(int clipPx, boolean suppressTop) {
        int c = Math.max(0, clipPx);
        if (c != topClipPx || suppressTop != suppressTopBlur) {
            topClipPx = c;
            suppressTopBlur = suppressTop;
            invalidateSelf();
        }
    }

    public void setEdgeStrengths(float top, float bottom) {
        float t = Math.max(0f, Math.min(1f, top));
        float b = Math.max(0f, Math.min(1f, bottom));
        if (Math.abs(t - topStrength) > 0.002f || Math.abs(b - bottomStrength) > 0.002f) {
            topStrength = t;
            bottomStrength = b;
            invalidateSelf();
        }
    }

    public boolean isIdle() {
        return topStrength <= 0.002f && bottomStrength <= 0.002f;
    }

    public void releaseResources() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            discardNode(topSoftNodeObj);
            discardNode(topStrongNodeObj);
            discardNode(botSoftNodeObj);
            discardNode(botStrongNodeObj);
        }
        topSoftNodeObj = null;
        topStrongNodeObj = null;
        botSoftNodeObj = null;
        botStrongNodeObj = null;
        softEffectObj = null;
        strongEffectObj = null;
        cachedSoftSigma = -1f;
        cachedStrongSigma = -1f;
    }

    private static void discardNode(Object nodeObj) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && nodeObj instanceof RenderNode node) {
            try {
                node.discardDisplayList();
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    protected void onBoundsChange(Rect bounds) {
        super.onBoundsChange(bounds);
        cachedW = -1;
        cachedH = -1;
    }

    @Override
    public void draw(Canvas canvas) {
        if (capturing) return;

        ViewGroup host = hostRef.get();
        if (host == null || !host.isAttachedToWindow()) return;

        int w = host.getWidth();
        int h = host.getHeight();
        if (w <= 0 || h <= 0) return;

        float effTopStrength = suppressTopBlur ? 0f : topStrength;
        if (!suppressTopBlur && effTopStrength <= 0.002f && customTopBandPx > 0f
                && hasChildInTopBand(host, customTopBandPx, density)) {
            effTopStrength = 1f;
        }
        float effBottomStrength = bottomStrength;
        if (effTopStrength <= 0.002f && effBottomStrength <= 0.002f) return;

        int maxBand = Math.max(Math.round(16f * density), Math.round(h * MAX_BAND_HEIGHT_FRACTION));
        int defaultSoft = Math.round(BAND_SOFT_DP * density);
        int defaultStrong = Math.round(BAND_STRONG_DP * density);
        int topSoftBand = Math.min(maxBand, customTopBandPx > 0f ? Math.round(customTopBandPx) : defaultSoft);
        int topStrongBand = Math.min(topSoftBand,
                customTopBandPx > 0f ? Math.round(topSoftBand * 0.72f) : defaultStrong);
        int botSoftBand = Math.min(maxBand, customBottomBandPx > 0f ? Math.round(customBottomBandPx) : defaultSoft);
        int botStrongBand = Math.min(botSoftBand,
                customBottomBandPx > 0f ? Math.round(botSoftBand * 0.72f) : defaultStrong);
        if (topSoftBand <= 1 && botSoftBand <= 1) return;

        boolean useRenderNode = blurEnabled
                && !renderNodeFailed
                && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                && canvas.isHardwareAccelerated();

        ensureShaders(w, h, topSoftBand, topStrongBand, botSoftBand, botStrongBand, useRenderNode);

        int scrollX = host.getScrollX();
        int scrollY = host.getScrollY();

        int savedScroll = canvas.save();
        try {
            canvas.translate(scrollX, scrollY);
            if (topClipPx > 0) {
                canvas.clipRect(0, Math.min(h, topClipPx), w, h);
            }

            if (effTopStrength > 0.002f && topSoftBand > 1) {
                if (useRenderNode) {
                    drawProgressiveBlurEdge(canvas, host, w, 0, topSoftBand, topStrongBand,
                            effTopStrength, true, scrollX, scrollY);
                }
                if (tintPaintTop.getShader() != null) {
                    tintPaintTop.setAlpha(Math.round(255f * effTopStrength));
                    canvas.drawRect(0f, 0f, w, topSoftBand, tintPaintTop);
                }
            }

            if (effBottomStrength > 0.002f && botSoftBand > 1) {
                int botSoftTop = h - botSoftBand;
                if (useRenderNode) {
                    drawProgressiveBlurEdge(canvas, host, w, botSoftTop, botSoftBand, botStrongBand,
                            effBottomStrength, false, scrollX, scrollY);
                }
                if (tintPaintBot.getShader() != null) {
                    tintPaintBot.setAlpha(Math.round(255f * effBottomStrength));
                    canvas.drawRect(0f, botSoftTop, w, h, tintPaintBot);
                }
            }
        } catch (Throwable ignored) {
            renderNodeFailed = true;
        } finally {
            canvas.restoreToCount(savedScroll);
        }
    }

    private static boolean hasChildInTopBand(ViewGroup host, float bandPx, float density) {
        int scrollY = host.getScrollY();
        float limit = scrollY + Math.max(0f, bandPx - 18f * density);
        for (int i = 0, c = host.getChildCount(); i < c; i++) {
            View child = host.getChildAt(i);
            if (child == null || child.getVisibility() != View.VISIBLE || child.getAlpha() <= 0.01f) {
                continue;
            }
            float ct = child.getTop() + child.getTranslationY();
            if (ct < limit) {
                return true;
            }
        }
        return false;
    }

    private void drawProgressiveBlurEdge(
            Canvas canvas,
            ViewGroup host,
            int w,
            int softTop,
            int softBand,
            int strongBand,
            float strength,
            boolean isTop,
            int scrollX,
            int scrollY) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return;

        ensureRenderNodes();
        RenderNode softNode = (RenderNode) (isTop ? topSoftNodeObj : botSoftNodeObj);
        RenderNode strongNode = (RenderNode) (isTop ? topStrongNodeObj : botStrongNodeObj);
        if (softNode == null || strongNode == null) return;

        int strongTop = isTop ? 0 : (softTop + softBand - strongBand);
        int softBottom = softTop + softBand;
        int strongBottom = strongTop + strongBand;

        // 1. Record intersecting children into the two edge RenderNodes (O(1) visible edge row).
        capturing = true;
        try {
            recordEdgeBand(softNode, host, w, softTop, softBand, scrollX, scrollY, BLUR_SOFT_DP * density, true);
            recordEdgeBand(strongNode, host, w, strongTop, strongBand, scrollX, scrollY, BLUR_STRONG_DP * density, false);
        } catch (Throwable ignored) {
            renderNodeFailed = true;
            return;
        } finally {
            capturing = false;
        }

        // 2. Composite soft progressive tier with linear alpha mask.
        alphaPaint.setAlpha(Math.round(255f * strength));
        int layerSoft = canvas.saveLayer(0f, softTop, w, softBottom, alphaPaint);
        try {
            canvas.translate(0f, softTop);
            canvas.drawRenderNode(softNode);
            canvas.drawRect(0f, 0f, w, softBand, isTop ? maskPaintTopSoft : maskPaintBotSoft);
        } finally {
            canvas.restoreToCount(layerSoft);
        }

        // 3. Composite strong outer tier with tighter linear alpha mask.
        int layerStrong = canvas.saveLayer(0f, strongTop, w, strongBottom, alphaPaint);
        try {
            canvas.translate(0f, strongTop);
            canvas.drawRenderNode(strongNode);
            canvas.drawRect(0f, 0f, w, strongBand, isTop ? maskPaintTopStrong : maskPaintBotStrong);
        } finally {
            canvas.restoreToCount(layerStrong);
        }
    }

    private void recordEdgeBand(
            RenderNode node,
            ViewGroup host,
            int w,
            int bandTop,
            int bandHeight,
            int scrollX,
            int scrollY,
            float sigmaPx,
            boolean isSoft) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return;
        node.setPosition(0, 0, w, bandHeight);
        RenderEffect effect;
        if (isSoft) {
            if (softEffectObj == null || Math.abs(cachedSoftSigma - sigmaPx) > 0.25f) {
                softEffectObj = RenderEffect.createBlurEffect(sigmaPx, sigmaPx, Shader.TileMode.CLAMP);
                cachedSoftSigma = sigmaPx;
            }
            effect = (RenderEffect) softEffectObj;
        } else {
            if (strongEffectObj == null || Math.abs(cachedStrongSigma - sigmaPx) > 0.25f) {
                strongEffectObj = RenderEffect.createBlurEffect(sigmaPx, sigmaPx, Shader.TileMode.CLAMP);
                cachedStrongSigma = sigmaPx;
            }
            effect = (RenderEffect) strongEffectObj;
        }
        node.setRenderEffect(effect);

        RecordingCanvas rc = node.beginRecording(w, bandHeight);
        try {
            int visTop = scrollY + bandTop;
            int visBottom = visTop + bandHeight;
            for (int i = 0, c = host.getChildCount(); i < c; i++) {
                View child = host.getChildAt(i);
                if (child == null || child.getVisibility() != View.VISIBLE || child.getAlpha() <= 0.01f) {
                    continue;
                }
                float ct = child.getTop() + child.getTranslationY();
                float cb = child.getBottom() + child.getTranslationY();
                if (cb < visTop - sigmaPx || ct > visBottom + sigmaPx) {
                    continue;
                }
                int cs = rc.save();
                try {
                    rc.translate(
                            child.getLeft() + child.getTranslationX() - scrollX,
                            ct - visTop);
                    float alpha = child.getAlpha();
                    if (alpha < 0.99f) {
                        rc.saveLayerAlpha(0f, 0f, child.getWidth(), child.getHeight(),
                                Math.round(alpha * 255f));
                        child.draw(rc);
                        rc.restore();
                    } else {
                        child.draw(rc);
                    }
                } finally {
                    rc.restoreToCount(cs);
                }
            }
        } finally {
            node.endRecording();
        }
    }

    private void ensureRenderNodes() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return;
        if (topSoftNodeObj == null) topSoftNodeObj = new RenderNode("scroll-edge-top-soft");
        if (topStrongNodeObj == null) topStrongNodeObj = new RenderNode("scroll-edge-top-strong");
        if (botSoftNodeObj == null) botSoftNodeObj = new RenderNode("scroll-edge-bot-soft");
        if (botStrongNodeObj == null) botStrongNodeObj = new RenderNode("scroll-edge-bot-strong");
    }

    private void ensureShaders(
            int w,
            int h,
            int topSoftBand,
            int topStrongBand,
            int botSoftBand,
            int botStrongBand,
            boolean useRenderNode) {
        if (cachedW == w && cachedH == h
                && cachedTopSoftBand == topSoftBand
                && cachedTopStrongBand == topStrongBand
                && cachedBotSoftBand == botSoftBand
                && cachedBotStrongBand == botStrongBand
                && cachedTintColor == tintColor
                && cachedUsedRenderNode == useRenderNode) {
            return;
        }
        cachedW = w;
        cachedH = h;
        cachedTopSoftBand = topSoftBand;
        cachedTopStrongBand = topStrongBand;
        cachedBotSoftBand = botSoftBand;
        cachedBotStrongBand = botStrongBand;
        cachedTintColor = tintColor;
        cachedUsedRenderNode = useRenderNode;

        // Smooth cubic-like DST_IN alpha masks for progressive feathering.
        int[] topMask = new int[]{
                Color.argb(255, 255, 255, 255),
                Color.argb(200, 255, 255, 255),
                Color.argb(82, 255, 255, 255),
                Color.argb(0, 255, 255, 255)
        };
        int[] botMask = new int[]{
                Color.argb(0, 255, 255, 255),
                Color.argb(82, 255, 255, 255),
                Color.argb(200, 255, 255, 255),
                Color.argb(255, 255, 255, 255)
        };
        float[] stops = new float[]{0f, 0.40f, 0.74f, 1f};

        maskPaintTopSoft.setShader(new LinearGradient(0f, 0f, 0f, Math.max(1, topSoftBand), topMask, stops, Shader.TileMode.CLAMP));
        maskPaintTopStrong.setShader(new LinearGradient(0f, 0f, 0f, Math.max(1, topStrongBand), topMask, stops, Shader.TileMode.CLAMP));
        maskPaintBotSoft.setShader(new LinearGradient(0f, 0f, 0f, Math.max(1, botSoftBand), botMask, stops, Shader.TileMode.CLAMP));
        maskPaintBotStrong.setShader(new LinearGradient(0f, 0f, 0f, Math.max(1, botStrongBand), botMask, stops, Shader.TileMode.CLAMP));

        // Keep tint ultra-light when real GPU RenderNode blur is active so no black band appears
        // behind the floating top/bottom icons and labels.
        int r = Color.red(tintColor);
        int g = Color.green(tintColor);
        int b = Color.blue(tintColor);
        int peakA = useRenderNode
                ? Math.min(30, Math.round(Color.alpha(tintColor) * 0.18f))
                : Math.min(72, Math.round(Color.alpha(tintColor) * 0.36f));
        int midA = Math.round(peakA * 0.42f);
        int softA = Math.round(peakA * 0.10f);

        int[] topTint = new int[]{
                Color.argb(peakA, r, g, b),
                Color.argb(midA, r, g, b),
                Color.argb(softA, r, g, b),
                Color.argb(0, r, g, b)
        };
        int[] botTint = new int[]{
                Color.argb(0, r, g, b),
                Color.argb(softA, r, g, b),
                Color.argb(midA, r, g, b),
                Color.argb(peakA, r, g, b)
        };
        tintPaintTop.setShader(peakA > 0
                ? new LinearGradient(0f, 0f, 0f, Math.max(1, topSoftBand), topTint, stops, Shader.TileMode.CLAMP)
                : null);
        tintPaintBot.setShader(peakA > 0
                ? new LinearGradient(0f, h - Math.max(1, botSoftBand), 0f, h, botTint, stops, Shader.TileMode.CLAMP)
                : null);
    }

    @Override
    public void setAlpha(int alpha) {
        // Controlled via edge strength ramps.
    }

    @Override
    public void setColorFilter(ColorFilter colorFilter) {
        // Unused.
    }

    @Override
    @SuppressWarnings("deprecation")
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
