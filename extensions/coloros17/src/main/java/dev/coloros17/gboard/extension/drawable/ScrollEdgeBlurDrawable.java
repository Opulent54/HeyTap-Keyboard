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
    private static final float BAND_SOFT_DP = 36f;
    private static final float BAND_STRONG_DP = 20f;
    private static final float BLUR_SOFT_DP = 4.5f;
    private static final float BLUR_STRONG_DP = 12f;
    private static final float MAX_BAND_HEIGHT_FRACTION = 0.24f;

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

    private int cachedW = -1;
    private int cachedH = -1;
    private int cachedSoftBand = -1;
    private int cachedStrongBand = -1;
    private int tintColor = 0;
    private int cachedTintColor = 0;

    private float topStrength;
    private float bottomStrength;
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
        if (topStrength <= 0.002f && bottomStrength <= 0.002f) return;

        ViewGroup host = hostRef.get();
        if (host == null || !host.isAttachedToWindow()) return;

        int w = host.getWidth();
        int h = host.getHeight();
        if (w <= 0 || h <= 0) return;

        int maxBand = Math.max(Math.round(14f * density), Math.round(h * MAX_BAND_HEIGHT_FRACTION));
        int softBand = Math.min(maxBand, Math.round(BAND_SOFT_DP * density));
        int strongBand = Math.min(softBand, Math.round(BAND_STRONG_DP * density));
        if (softBand <= 1) return;

        ensureShaders(w, h, softBand, strongBand);

        int scrollX = host.getScrollX();
        int scrollY = host.getScrollY();

        boolean useRenderNode = blurEnabled
                && !renderNodeFailed
                && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                && canvas.isHardwareAccelerated();

        int savedScroll = canvas.save();
        try {
            canvas.translate(scrollX, scrollY);

            if (topStrength > 0.002f) {
                if (useRenderNode) {
                    drawProgressiveBlurEdge(canvas, host, w, 0, softBand, strongBand,
                            topStrength, true, scrollX, scrollY);
                }
                tintPaintTop.setAlpha(Math.round(255f * topStrength));
                canvas.drawRect(0f, 0f, w, softBand, tintPaintTop);
            }

            if (bottomStrength > 0.002f) {
                int botSoftTop = h - softBand;
                if (useRenderNode) {
                    drawProgressiveBlurEdge(canvas, host, w, botSoftTop, softBand, strongBand,
                            bottomStrength, false, scrollX, scrollY);
                }
                tintPaintBot.setAlpha(Math.round(255f * bottomStrength));
                canvas.drawRect(0f, botSoftTop, w, h, tintPaintBot);
            }
        } catch (Throwable ignored) {
            renderNodeFailed = true;
        } finally {
            canvas.restoreToCount(savedScroll);
        }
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
            recordEdgeBand(softNode, host, w, softTop, softBand, scrollX, scrollY, BLUR_SOFT_DP * density);
            recordEdgeBand(strongNode, host, w, strongTop, strongBand, scrollX, scrollY, BLUR_STRONG_DP * density);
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
            float sigmaPx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return;
        node.setPosition(0, 0, w, bandHeight);
        node.setRenderEffect(RenderEffect.createBlurEffect(sigmaPx, sigmaPx, Shader.TileMode.CLAMP));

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

    private void ensureShaders(int w, int h, int softBand, int strongBand) {
        if (cachedW == w && cachedH == h
                && cachedSoftBand == softBand
                && cachedStrongBand == strongBand
                && cachedTintColor == tintColor) {
            return;
        }
        cachedW = w;
        cachedH = h;
        cachedSoftBand = softBand;
        cachedStrongBand = strongBand;
        cachedTintColor = tintColor;

        // Smooth cubic-like DST_IN alpha masks for progressive feathering.
        int[] topMask = new int[]{
                Color.argb(255, 255, 255, 255),
                Color.argb(180, 255, 255, 255),
                Color.argb(72, 255, 255, 255),
                Color.argb(0, 255, 255, 255)
        };
        int[] botMask = new int[]{
                Color.argb(0, 255, 255, 255),
                Color.argb(72, 255, 255, 255),
                Color.argb(180, 255, 255, 255),
                Color.argb(255, 255, 255, 255)
        };
        float[] stops = new float[]{0f, 0.35f, 0.72f, 1f};

        maskPaintTopSoft.setShader(new LinearGradient(0f, 0f, 0f, softBand, topMask, stops, Shader.TileMode.CLAMP));
        maskPaintTopStrong.setShader(new LinearGradient(0f, 0f, 0f, strongBand, topMask, stops, Shader.TileMode.CLAMP));
        maskPaintBotSoft.setShader(new LinearGradient(0f, 0f, 0f, softBand, botMask, stops, Shader.TileMode.CLAMP));
        maskPaintBotStrong.setShader(new LinearGradient(0f, 0f, 0f, strongBand, botMask, stops, Shader.TileMode.CLAMP));

        // Subtle matching glass-tint feather so high-contrast emojis/text dissolve seamlessly into edges.
        int r = Color.red(tintColor);
        int g = Color.green(tintColor);
        int b = Color.blue(tintColor);
        int peakA = Math.max(24, Math.min(132, Math.round(Color.alpha(tintColor) * 0.58f)));
        int midA = Math.round(peakA * 0.42f);
        int softA = Math.round(peakA * 0.12f);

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
        tintPaintTop.setShader(new LinearGradient(0f, 0f, 0f, softBand, topTint, stops, Shader.TileMode.CLAMP));
        tintPaintBot.setShader(new LinearGradient(0f, h - softBand, 0f, h, botTint, stops, Shader.TileMode.CLAMP));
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
