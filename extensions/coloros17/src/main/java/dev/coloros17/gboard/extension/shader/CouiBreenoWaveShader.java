package dev.coloros17.gboard.extension.shader;

import android.graphics.BlendMode;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Build;

import androidx.annotation.RequiresApi;

/**
 * Renders subtle, borderless, deeply blurred aurora color glow clouds behind the animated
 * 7-bar ColorOS spacebar waveform (no colorful border rim, no horizontal line, no heavy backdrop).
 *
 * <p>Uses GPU-accelerated AGSL {@link RuntimeShader} on Android 13+ (API 33+) with a layered
 * {@link RadialGradient} fallback on Android 8-12.
 */
public final class CouiBreenoWaveShader {
    private static final Object LOCK = new Object();
    private static final Paint AGSL_PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint FALLBACK_BLOB = new Paint(Paint.ANTI_ALIAS_FLAG);

    private static volatile boolean initAttempted;
    private static volatile Object compiledShader; // RuntimeShader on API 33+

    private static final String SUBTLE_AURORA_AGSL = ""
            + "uniform float2 uSize;\n"
            + "uniform float uRadius;\n"
            + "uniform float uPhase;\n"
            + "uniform float uProgress;\n"
            + "uniform float uDark;\n"
            + "float sdRoundRect(float2 p, float2 halfSize, float r) {\n"
            + "    float2 q = abs(p) - halfSize + r;\n"
            + "    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;\n"
            + "}\n"
            + "float gaussian(float x, float center, float sigma) {\n"
            + "    float d = (x - center) / max(sigma, 0.001);\n"
            + "    return exp(-0.5 * d * d);\n"
            + "}\n"
            + "half4 main(float2 fragCoord) {\n"
            + "    float w = max(uSize.x, 1.0);\n"
            + "    float h = max(uSize.y, 1.0);\n"
            + "    float p = clamp(uProgress, 0.0, 1.0);\n"
            + "    float ease = 1.0 - pow(1.0 - p, 3.0);\n"
            + "    float2 halfSize = uSize * 0.5;\n"
            + "    float r = min(uRadius, min(halfSize.x, halfSize.y));\n"
            + "    float dist = sdRoundRect(fragCoord - halfSize, halfSize, r);\n"
            + "    if (dist > 0.5) return half4(0.0);\n"
            + "    float pillAA = 1.0 - smoothstep(-0.5, 0.5, dist);\n"
            + "    float u = clamp(fragCoord.x / w, 0.0, 1.0);\n"
            + "    float v = clamp(fragCoord.y / h, 0.0, 1.0);\n"
            + "    float yc = (v - 0.5) * 2.0;\n"
            + "    float ph = uPhase;\n"
            // Centered elliptical breathing envelope so colors stay softly clustered around the waveform.
            + "    float radialX = gaussian(u, 0.5, 0.24 + 0.06 * ease);\n"
            + "    float radialY = gaussian(yc, 0.0, 0.72 + 0.14 * sin(ph * 0.9));\n"
            + "    float cluster = radialX * radialY;\n"
            // Four subtle, deeply blurred drifting aurora color clouds around the 7-bar waveform.
            + "    float c1x = 0.34 + 0.07 * sin(ph * 0.62);\n"
            + "    float c1y = 0.18 * sin(ph * 0.78 + 0.3);\n"
            + "    float c2x = 0.47 + 0.08 * sin(ph * 0.51 + 1.8);\n"
            + "    float c2y = -0.20 * cos(ph * 0.69 + 1.2);\n"
            + "    float c3x = 0.56 + 0.08 * cos(ph * 0.55 + 2.6);\n"
            + "    float c3y = 0.18 * sin(ph * 0.73 + 2.3);\n"
            + "    float c4x = 0.66 + 0.07 * sin(ph * 0.64 + 3.9);\n"
            + "    float c4y = -0.15 * sin(ph * 0.60 + 3.4);\n"
            + "    float b1 = gaussian(u, c1x, 0.17) * gaussian(yc, c1y, 0.66);\n"
            + "    float b2 = gaussian(u, c2x, 0.18) * gaussian(yc, c2y, 0.70);\n"
            + "    float b3 = gaussian(u, c3x, 0.17) * gaussian(yc, c3y, 0.66);\n"
            + "    float b4 = gaussian(u, c4x, 0.16) * gaussian(yc, c4y, 0.64);\n"
            + "    float3 colCyan   = float3(0.16, 0.84, 1.00);\n"
            + "    float3 colViolet = float3(0.54, 0.46, 1.00);\n"
            + "    float3 colPink   = float3(0.95, 0.44, 0.84);\n"
            + "    float3 colGold   = float3(1.00, 0.78, 0.42);\n"
            + "    float intensity = mix(0.30, 0.46, uDark) * ease;\n"
            + "    float3 glow = (colCyan * b1 + colViolet * b2 + colPink * b3 + colGold * b4) * intensity * (0.45 + 0.55 * cluster);\n"
            // Gentle edge fade so there is zero visible border stroke or clipping seam.
            + "    float edgeFade = smoothstep(0.0, 0.14, u) * (1.0 - smoothstep(0.86, 1.0, u));\n"
            + "    glow *= (0.25 + 0.75 * edgeFade);\n"
            + "    float a = clamp(max(glow.r, max(glow.g, glow.b)) * 1.15, 0.0, 0.72) * pillAA;\n"
            + "    float3 rgb = min(glow * pillAA, float3(a));\n"
            + "    return half4(rgb, a);\n"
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
                    && drawAgsl(canvas, width, height, cornerRadiusPx, progress, phase, dark)) {
                return;
            }
            drawCanvasFallback(canvas, width, height, progress, phase, dark);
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
                    compiledShader = new RuntimeShader(SUBTLE_AURORA_AGSL);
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
     * Pre-API 33 / software-canvas fallback: subtle drifting RadialGradient aurora clouds
     * softly clustered around the animated 7-bar waveform.
     */
    private static void drawCanvasFallback(
            Canvas canvas,
            int width,
            int height,
            float progress,
            float phase,
            boolean dark) {
        float inv = 1f - Math.max(0f, Math.min(1f, progress));
        float ease = 1f - inv * inv * inv;
        float cy = height * 0.5f;
        float rad = Math.max(height * 0.92f, width * 0.22f);
        float alpha = ease * (dark ? 0.34f : 0.22f);

        drawAuroraBlob(canvas,
                width * (0.34f + 0.06f * (float) Math.sin(phase * 0.62f)),
                cy + height * 0.10f * (float) Math.sin(phase * 0.78f),
                rad, 0xFF29D6FF, alpha);
        drawAuroraBlob(canvas,
                width * (0.47f + 0.07f * (float) Math.sin(phase * 0.51f + 1.8f)),
                cy - height * 0.12f * (float) Math.cos(phase * 0.69f),
                rad * 1.05f, 0xFF8A75FF, alpha);
        drawAuroraBlob(canvas,
                width * (0.56f + 0.07f * (float) Math.cos(phase * 0.55f + 2.6f)),
                cy + height * 0.10f * (float) Math.sin(phase * 0.73f + 1.4f),
                rad, 0xFFF270D6, alpha);
        drawAuroraBlob(canvas,
                width * (0.66f + 0.06f * (float) Math.sin(phase * 0.64f + 3.9f)),
                cy - height * 0.08f * (float) Math.sin(phase * 0.60f + 2.8f),
                rad * 0.95f, 0xFFFFC76B, alpha);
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
