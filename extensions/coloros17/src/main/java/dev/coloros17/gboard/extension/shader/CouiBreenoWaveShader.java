package dev.coloros17.gboard.extension.shader;

import android.graphics.BlendMode;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Build;

import androidx.annotation.RequiresApi;

/**
 * Renders a borderless, deeply blurred, aesthetic aurora waveform morph entirely inside the
 * spacebar glass keycap (zero colorful border rim).
 *
 * <p>As {@code progress} transitions {@code 0 -> 1}, seven glowing vertical nodes matching the
 * resting ColorOS waveform bars bloom, soften, spread outward, and melt seamlessly into drifting
 * blurred cyan/violet/magenta/gold aurora color clouds with a delicate flowing mist core.
 *
 * <p>Uses GPU-accelerated AGSL {@link RuntimeShader} on Android 13+ (API 33+) and layered
 * {@link RadialGradient} color clouds on Android 8-12.
 */
public final class CouiBreenoWaveShader {
    private static final Object LOCK = new Object();
    private static final Paint AGSL_PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint FALLBACK_FILL = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint FALLBACK_BLOB = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint FALLBACK_CORE = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final RectF FALLBACK_RECT = new RectF();
    private static final Path FALLBACK_PATH = new Path();

    private static volatile boolean initAttempted;
    private static volatile Object compiledShader; // RuntimeShader on API 33+

    private static final String AURORA_WAVE_AGSL = ""
            + "uniform float2 uSize;\n"
            + "uniform float uRadius;\n"
            + "uniform float uPhase;\n"
            + "uniform float uProgress;\n"
            + "uniform float uDensity;\n"
            + "uniform float uDark;\n"
            + "float sdRoundRect(float2 p, float2 halfSize, float r) {\n"
            + "    float2 q = abs(p) - halfSize + r;\n"
            + "    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;\n"
            + "}\n"
            + "float gaussian(float x, float center, float sigma) {\n"
            + "    float d = (x - center) / max(sigma, 0.001);\n"
            + "    return exp(-0.5 * d * d);\n"
            + "}\n"
            + "float3 auroraSpectrum(float t) {\n"
            + "    float x = clamp(t, 0.0, 1.0);\n"
            + "    float3 c0 = float3(0.14, 0.86, 1.00);\n" // soft electric cyan
            + "    float3 c1 = float3(0.32, 0.62, 1.00);\n" // sky/cobalt blue
            + "    float3 c2 = float3(0.62, 0.44, 1.00);\n" // lavender violet
            + "    float3 c3 = float3(0.94, 0.42, 0.86);\n" // dreamy orchid magenta
            + "    float3 c4 = float3(1.00, 0.60, 0.44);\n" // warm coral peach
            + "    float3 c5 = float3(1.00, 0.86, 0.48);\n" // soft radiant gold
            + "    if (x < 0.22) return mix(c0, c1, x / 0.22);\n"
            + "    if (x < 0.46) return mix(c1, c2, (x - 0.22) / 0.24);\n"
            + "    if (x < 0.68) return mix(c2, c3, (x - 0.46) / 0.22);\n"
            + "    if (x < 0.86) return mix(c3, c4, (x - 0.68) / 0.18);\n"
            + "    return mix(c4, c5, (x - 0.86) / 0.14);\n"
            + "}\n"
            + "float barNode(float ux, float yc, float centerX, float halfH, float sigmaX, float sigmaY) {\n"
            + "    float gx = gaussian(ux, centerX, sigmaX);\n"
            + "    float dy = max(abs(yc) - halfH, 0.0);\n"
            + "    float gy = exp(-0.5 * (dy * dy) / max(sigmaY * sigmaY, 0.0001));\n"
            + "    return gx * gy;\n"
            + "}\n"
            + "half4 main(float2 fragCoord) {\n"
            + "    float w = max(uSize.x, 1.0);\n"
            + "    float h = max(uSize.y, 1.0);\n"
            + "    float p = clamp(uProgress, 0.0, 1.0);\n"
            + "    float ease = 1.0 - pow(1.0 - p, 3.0);\n"
            + "    float melt = smoothstep(0.08, 0.88, p);\n"
            + "    float2 halfSize = uSize * 0.5;\n"
            + "    float r = min(uRadius, min(halfSize.x, halfSize.y));\n"
            + "    float dist = sdRoundRect(fragCoord - halfSize, halfSize, r);\n"
            + "    if (dist > 0.5) return half4(0.0);\n"
            + "    float pillAA = 1.0 - smoothstep(-0.5, 0.5, dist);\n"
            + "    float u = clamp(fragCoord.x / w, 0.0, 1.0);\n"
            + "    float v = clamp(fragCoord.y / h, 0.0, 1.0);\n"
            + "    float yc = (v - 0.5) * 2.0;\n"
            + "    float ph = uPhase;\n"
            // Gentle translucent frosted wash (no heavy black slab, no colorful border rim).
            + "    float bgAlpha = ease * mix(0.32, 0.52, uDark);\n"
            + "    float3 bgCol = mix(float3(0.08, 0.09, 0.14), float3(0.03, 0.035, 0.06), uDark) * bgAlpha;\n"
            // 1. Seven blurred glowing waveform nodes that start at the icon bars, bounce, widen, and melt outward.
            + "    float px = max(uDensity, 1.0);\n"
            + "    float restingStep = (4.05 * px) / w;\n"
            + "    float spread = mix(1.0, 3.1, ease * ease);\n"
            + "    float sigX = mix(0.012, 0.14, melt);\n"
            + "    float sigY = mix(0.16, 0.58, melt);\n"
            + "    float nodeFade = (1.0 - smoothstep(0.65, 1.0, melt));\n"
            + "    float n0 = barNode(u, yc, 0.5 - 3.0 * restingStep * spread, 0.12 + 0.18 * (0.5 + 0.5 * sin(ph * 1.9 + 0.0)), sigX, sigY);\n"
            + "    float n1 = barNode(u, yc, 0.5 - 2.0 * restingStep * spread, 0.22 + 0.24 * (0.5 + 0.5 * sin(ph * 2.1 + 0.9)), sigX, sigY);\n"
            + "    float n2 = barNode(u, yc, 0.5 - 1.0 * restingStep * spread, 0.34 + 0.26 * (0.5 + 0.5 * sin(ph * 2.3 + 1.8)), sigX, sigY);\n"
            + "    float n3 = barNode(u, yc, 0.5,                                0.28 + 0.28 * (0.5 + 0.5 * sin(ph * 1.8 + 2.7)), sigX, sigY);\n"
            + "    float n4 = barNode(u, yc, 0.5 + 1.0 * restingStep * spread, 0.20 + 0.24 * (0.5 + 0.5 * sin(ph * 2.2 + 3.6)), sigX, sigY);\n"
            + "    float n5 = barNode(u, yc, 0.5 + 2.0 * restingStep * spread, 0.24 + 0.24 * (0.5 + 0.5 * sin(ph * 2.0 + 4.5)), sigX, sigY);\n"
            + "    float n6 = barNode(u, yc, 0.5 + 3.0 * restingStep * spread, 0.12 + 0.18 * (0.5 + 0.5 * sin(ph * 1.85 + 5.4)), sigX, sigY);\n"
            + "    float barGlow = clamp(n0 + n1 + n2 + n3 + n4 + n5 + n6, 0.0, 1.35) * ease * nodeFade;\n"
            + "    float3 barSpec = auroraSpectrum(clamp((u - 0.12) / 0.76 + 0.08 * sin(ph * 0.6), 0.0, 1.0));\n"
            + "    float3 morphedBars = barSpec * barGlow * 0.92;\n"
            // 2. Deeply blurred, flowing aurora color clouds (cyan, violet, magenta, warm peach-gold).
            + "    float cloudFade = smoothstep(0.06, 0.78, p);\n"
            + "    float edgeFeather = smoothstep(0.0, 0.16, u) * (1.0 - smoothstep(0.84, 1.0, u));\n"
            + "    float softMask = cloudFade * (0.35 + 0.65 * edgeFeather);\n"
            + "    float c1x = 0.24 + 0.10 * sin(ph * 0.58);\n"
            + "    float c1y = 0.16 * sin(ph * 0.76 + 0.4);\n"
            + "    float c2x = 0.46 + 0.11 * sin(ph * 0.49 + 1.9);\n"
            + "    float c2y = -0.18 * cos(ph * 0.68 + 1.1);\n"
            + "    float c3x = 0.64 + 0.10 * cos(ph * 0.53 + 2.7);\n"
            + "    float c3y = 0.17 * sin(ph * 0.72 + 2.4);\n"
            + "    float c4x = 0.80 + 0.09 * sin(ph * 0.61 + 4.0);\n"
            + "    float c4y = -0.14 * sin(ph * 0.64 + 3.7);\n"
            + "    float b1 = gaussian(u, c1x, 0.23) * gaussian(yc, c1y, 0.68 + 0.14 * sin(ph * 1.1));\n"
            + "    float b2 = gaussian(u, c2x, 0.24) * gaussian(yc, c2y, 0.72 + 0.14 * cos(ph * 0.95));\n"
            + "    float b3 = gaussian(u, c3x, 0.23) * gaussian(yc, c3y, 0.68 + 0.15 * sin(ph * 1.2 + 1.5));\n"
            + "    float b4 = gaussian(u, c4x, 0.22) * gaussian(yc, c4y, 0.66 + 0.13 * cos(ph * 1.05 + 2.8));\n"
            + "    float3 colCyan   = float3(0.10, 0.86, 1.00);\n"
            + "    float3 colViolet = float3(0.50, 0.44, 1.00);\n"
            + "    float3 colPink   = float3(0.95, 0.40, 0.86);\n"
            + "    float3 colGold   = float3(1.00, 0.76, 0.40);\n"
            + "    float3 aurora = (colCyan * b1 * 0.78 + colViolet * b2 * 0.76 + colPink * b3 * 0.78 + colGold * b4 * 0.74) * softMask;\n"
            // 3. Softly blurred horizontal flowing mist ribbon threading through the aurora clouds.
            + "    float waveY = 0.14 * sin(u * 6.5 - ph * 1.75) * edgeFeather\n"
            + "        + 0.08 * sin(u * 10.5 + ph * 1.35 + 1.1) * edgeFeather;\n"
            + "    float mistW = 0.24 + 0.14 * (0.5 + 0.5 * sin(u * 5.0 - ph * 1.1));\n"
            + "    float mistBand = gaussian(yc, waveY, mistW) * edgeFeather * cloudFade;\n"
            + "    float coreStrand = gaussian(yc, waveY, 0.085) * edgeFeather * cloudFade;\n"
            + "    float3 waveSpec = auroraSpectrum(clamp(u + 0.10 * sin(ph * 0.52 + u * 3.0), 0.0, 1.0));\n"
            + "    aurora += waveSpec * mistBand * 0.46;\n"
            + "    aurora += mix(waveSpec, float3(1.0), 0.62) * coreStrand * 0.58;\n"
            // Gentle inner edge feather so colors breathe softly inside the glass keycap (NO sharp border stroke).
            + "    float softEdge = 1.0 - 0.18 * (yc * yc * yc * yc);\n"
            + "    float3 glow = (morphedBars + aurora) * softEdge;\n"
            + "    glow = glow / (1.0 + glow * 0.30);\n"
            + "    float3 finalRgb = clamp(bgCol + glow, 0.0, 1.0);\n"
            + "    float glowLuma = max(glow.r, max(glow.g, glow.b));\n"
            + "    float finalAlpha = clamp(bgAlpha + glowLuma * (1.0 - bgAlpha), 0.0, 1.0) * pillAA;\n"
            + "    finalRgb = min(finalRgb * pillAA, float3(finalAlpha));\n"
            + "    return half4(finalRgb, finalAlpha);\n"
            + "}\n";

    private CouiBreenoWaveShader() {
    }

    public static void drawBreenoWave(
            Canvas canvas,
            Path clipPath,
            int width,
            int height,
            float cornerRadiusPx,
            float density,
            float progress,
            float phase,
            boolean dark) {
        if (progress <= 0.004f || width <= 8 || height <= 8) {
            return;
        }
        int saved = canvas.save();
        try {
            if (clipPath != null) {
                canvas.clipPath(clipPath);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    && canvas.isHardwareAccelerated()
                    && drawAgsl(canvas, width, height, cornerRadiusPx, density, progress, phase, dark)) {
                return;
            }
            drawCanvasFallback(canvas, width, height, cornerRadiusPx, density, progress, phase, dark);
        } catch (Throwable ignored) {
            // Never crash View draw traversal
        } finally {
            canvas.restoreToCount(saved);
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private static boolean drawAgsl(
            Canvas canvas,
            int width,
            int height,
            float cornerRadiusPx,
            float density,
            float progress,
            float phase,
            boolean dark) {
        RuntimeShader shader = obtainShader();
        if (shader == null) return false;
        synchronized (LOCK) {
            shader.setFloatUniform("uSize", width, height);
            shader.setFloatUniform("uRadius", cornerRadiusPx);
            shader.setFloatUniform("uPhase", phase);
            shader.setFloatUniform("uProgress", progress);
            shader.setFloatUniform("uDensity", density);
            shader.setFloatUniform("uDark", dark ? 1f : 0f);
            AGSL_PAINT.setShader(shader);
            AGSL_PAINT.setBlendMode(BlendMode.SRC_OVER);
            canvas.drawRect(0f, 0f, width, height, AGSL_PAINT);
            return true;
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private static RuntimeShader obtainShader() {
        if (initAttempted) {
            return (RuntimeShader) compiledShader;
        }
        synchronized (LOCK) {
            if (!initAttempted) {
                try {
                    compiledShader = new RuntimeShader(AURORA_WAVE_AGSL);
                } catch (Throwable ignored) {
                    compiledShader = null;
                } finally {
                    initAttempted = true;
                }
            }
            return (RuntimeShader) compiledShader;
        }
    }

    /**
     * Pre-API 33 / software-canvas fallback: borderless drifting blurred aurora radial clouds
     * and a softly feathered flowing white-mist ribbon.
     */
    private static void drawCanvasFallback(
            Canvas canvas,
            int width,
            int height,
            float cornerRadiusPx,
            float density,
            float progress,
            float phase,
            boolean dark) {
        float inv = 1f - Math.max(0f, Math.min(1f, progress));
        float ease = 1f - inv * inv * inv;
        float r = Math.min(cornerRadiusPx, Math.min(width, height) * 0.5f);
        float cy = height * 0.5f;

        // 1. Soft translucent glass wash (no harsh black slab, no colorful border rim).
        FALLBACK_RECT.set(0f, 0f, width, height);
        int bgA = Math.round(ease * (dark ? 132f : 86f));
        FALLBACK_FILL.setColor(dark ? Color.argb(bgA, 8, 9, 16) : Color.argb(bgA, 22, 24, 38));
        canvas.drawRoundRect(FALLBACK_RECT, r, r, FALLBACK_FILL);

        // 2. Four deeply blurred overlapping aurora color clouds.
        float rad = Math.max(height * 1.15f, width * 0.30f);
        drawAuroraBlob(canvas,
                width * (0.24f + 0.08f * (float) Math.sin(phase * 0.58f)),
                cy + height * 0.10f * (float) Math.sin(phase * 0.76f),
                rad, 0xFF1ADBFF, ease * 0.65f);
        drawAuroraBlob(canvas,
                width * (0.46f + 0.09f * (float) Math.sin(phase * 0.49f + 1.9f)),
                cy - height * 0.12f * (float) Math.cos(phase * 0.68f),
                rad * 1.05f, 0xFF8070FF, ease * 0.62f);
        drawAuroraBlob(canvas,
                width * (0.64f + 0.08f * (float) Math.cos(phase * 0.53f + 2.7f)),
                cy + height * 0.10f * (float) Math.sin(phase * 0.72f + 1.4f),
                rad, 0xFFF066DC, ease * 0.64f);
        drawAuroraBlob(canvas,
                width * (0.80f + 0.07f * (float) Math.sin(phase * 0.61f + 4.0f)),
                cy - height * 0.08f * (float) Math.sin(phase * 0.64f + 2.8f),
                rad * 0.96f, 0xFFFFC266, ease * 0.60f);

        // 3. Soft feathered flowing white mist strand through the middle.
        float startX = width * 0.08f;
        float endX = width * 0.92f;
        LinearGradient mistFade = new LinearGradient(
                startX, 0f, endX, 0f,
                new int[]{0x00FFFFFF, Color.argb(Math.round(ease * 155f), 255, 255, 255),
                        Color.argb(Math.round(ease * 170f), 255, 255, 255), 0x00FFFFFF},
                new float[]{0f, 0.30f, 0.70f, 1f},
                Shader.TileMode.CLAMP);
        FALLBACK_CORE.setShader(mistFade);
        FALLBACK_CORE.setStyle(Paint.Style.STROKE);
        FALLBACK_CORE.setStrokeCap(Paint.Cap.ROUND);
        FALLBACK_CORE.setStrokeWidth(Math.max(2f, 3.2f * density));

        FALLBACK_PATH.rewind();
        int steps = 20;
        for (int i = 0; i <= steps; i++) {
            float u = i / (float) steps;
            float x = startX + (endX - startX) * u;
            float env = (float) Math.sin(u * Math.PI);
            float y = cy + height * 0.10f * env * (float) Math.sin(u * 6.5 - phase * 1.75);
            if (i == 0) FALLBACK_PATH.moveTo(x, y);
            else FALLBACK_PATH.lineTo(x, y);
        }
        canvas.drawPath(FALLBACK_PATH, FALLBACK_CORE);
    }

    private static void drawAuroraBlob(
            Canvas canvas, float cx, float cy, float radius, int colorRgb, float alphaFactor) {
        int aCenter = Math.round(Math.max(0f, Math.min(1f, alphaFactor)) * 255f);
        if (aCenter <= 2) return;
        int rgb = colorRgb & 0x00FFFFFF;
        FALLBACK_BLOB.setShader(new RadialGradient(
                cx, cy, radius,
                new int[]{(aCenter << 24) | rgb, ((aCenter / 3) << 24) | rgb, Color.TRANSPARENT},
                new float[]{0f, 0.48f, 1f},
                Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, radius, FALLBACK_BLOB);
    }
}
