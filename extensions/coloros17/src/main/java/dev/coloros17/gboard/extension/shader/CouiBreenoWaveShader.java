package dev.coloros17.gboard.extension.shader;

import android.graphics.BlendMode;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Build;

import androidx.annotation.RequiresApi;

/**
 * Renders the flowing OPPO Breeno / ColorOS XiaoBu iridescent audio-ribbon animation
 * entirely within the spacebar rounded rectangle.
 *
 * <p>Uses a GPU-accelerated AGSL {@link RuntimeShader} on Android 13+ (API 33+) for silky
 * volumetric ribbon glow and iridescent border lighting, with a layered {@link LinearGradient}
 * Canvas fallback on Android 8-12.
 */
public final class CouiBreenoWaveShader {
    private static final Object LOCK = new Object();
    private static final Paint AGSL_PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint FALLBACK_FILL = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint FALLBACK_RIBBON = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint FALLBACK_GLOW = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint FALLBACK_CORE = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint FALLBACK_RIM = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Path FALLBACK_PATH = new Path();
    private static final RectF FALLBACK_RECT = new RectF();

    private static final int[] SPECTRUM_COLORS = {
            0xFF1AB8FF, // cyan-blue
            0xFF18E2F5, // electric cyan
            0xFF6B7AFF, // luminous blue-violet
            0xFFE057FA, // vivid orchid magenta
            0xFFFF8F4D, // warm coral amber
            0xFFFFDE66  // radiant gold
    };
    private static final float[] SPECTRUM_POS = {0.00f, 0.24f, 0.48f, 0.64f, 0.84f, 1.00f};

    private static volatile boolean initAttempted;
    private static volatile Object compiledShader; // RuntimeShader on API 33+

    private static final String BREENO_WAVE_AGSL = ""
            + "uniform float2 uSize;\n"
            + "uniform float uRadius;\n"
            + "uniform float uPhase;\n"
            + "uniform float uProgress;\n"
            + "uniform float uDensity;\n"
            + "float sdRoundRect(float2 p, float2 halfSize, float r) {\n"
            + "    float2 q = abs(p) - halfSize + r;\n"
            + "    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;\n"
            + "}\n"
            + "float3 breenoSpectrum(float t) {\n"
            + "    float x = clamp(t, 0.0, 1.0);\n"
            + "    float3 c0 = float3(0.10, 0.72, 1.00);\n" // cyan-blue
            + "    float3 c1 = float3(0.09, 0.89, 0.96);\n" // electric cyan
            + "    float3 c2 = float3(0.42, 0.48, 1.00);\n" // blue-violet
            + "    float3 c3 = float3(0.88, 0.34, 0.98);\n" // magenta-orchid
            + "    float3 c4 = float3(1.00, 0.56, 0.30);\n" // warm coral-amber
            + "    float3 c5 = float3(1.00, 0.87, 0.40);\n" // radiant gold
            + "    if (x < 0.24) return mix(c0, c1, x / 0.24);\n"
            + "    if (x < 0.48) return mix(c1, c2, (x - 0.24) / 0.24);\n"
            + "    if (x < 0.64) return mix(c2, c3, (x - 0.48) / 0.16);\n"
            + "    if (x < 0.84) return mix(c3, c4, (x - 0.64) / 0.20);\n"
            + "    return mix(c4, c5, (x - 0.84) / 0.16);\n"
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
            + "    float edgeDist = max(-dist, 0.0);\n"
            + "    float pillAA = 1.0 - smoothstep(-0.5, 0.5, dist);\n"
            + "    float u = clamp(fragCoord.x / w, 0.0, 1.0);\n"
            + "    float v = clamp(fragCoord.y / h, 0.0, 1.0);\n"
            + "    float yc = (v - 0.5) * 2.0;\n" // -1 top .. +1 bottom
            // Flowing horizontal color coordinate that gently shimmers without harsh wrap
            + "    float colorShift = 0.065 * sin(uPhase * 0.55 + u * 3.14159);\n"
            + "    float3 spec = breenoSpectrum(u + colorShift);\n"
            // Deep obsidian Breeno pill backdrop (keeps colors vivid on both dark & light themes)
            + "    float bgAlpha = ease * 0.90;\n"
            + "    float3 bgCol = float3(0.032, 0.036, 0.056) * bgAlpha;\n"
            // Subtle vertical vignette inside the pill for glass depth
            + "    float innerDark = 1.0 - 0.28 * yc * yc;\n"
            + "    bgCol *= innerDark;\n"
            // Outward horizontal reveal from center as the 7-bar icon morphs into the ribbon
            + "    float distFromCenter = abs(u - 0.5);\n"
            + "    float reveal = smoothstep(0.0, 0.16, (ease * 0.62) - distFromCenter);\n"
            // Taper ends gracefully to thin bright needles inside the rounded pill caps
            + "    float taperBase = smoothstep(0.01, 0.24, u) * (1.0 - smoothstep(0.76, 0.99, u));\n"
            + "    float endTaper = pow(max(taperBase, 0.0001), 0.72);\n"
            // 3 flowing organic audio-wave lobes (cyan-left, violet-center, amber-right)
            + "    float ph = uPhase;\n"
            + "    float c1 = 0.27 + 0.065 * sin(ph * 0.72);\n"
            + "    float c2 = 0.54 + 0.070 * sin(ph * 0.58 + 1.9);\n"
            + "    float c3 = 0.76 + 0.060 * cos(ph * 0.64 + 0.7);\n"
            + "    float env1 = gaussian(u, c1, 0.165) * (0.76 + 0.24 * sin(ph * 1.45 + 0.4));\n"
            + "    float env2 = gaussian(u, c2, 0.155) * (0.74 + 0.26 * sin(ph * 1.65 + 2.2));\n"
            + "    float env3 = gaussian(u, c3, 0.150) * (0.72 + 0.28 * cos(ph * 1.38 + 4.1));\n"
            + "    float sway1 = 0.06 * sin(u * 9.5 - ph * 1.9);\n"
            + "    float sway2 = 0.07 * sin(u * 11.2 + ph * 1.6 + 1.2);\n"
            + "    float sway3 = 0.055 * cos(u * 8.8 - ph * 2.1 + 2.8);\n"
            + "    float baseH = 0.11 + 0.04 * sin(u * 14.0 - ph * 2.3);\n"
            + "    float amp1 = (baseH + 0.44 * env1) * endTaper * reveal;\n"
            + "    float amp2 = (baseH + 0.48 * env2) * endTaper * reveal;\n"
            + "    float amp3 = (baseH + 0.41 * env3) * endTaper * reveal;\n"
            // Silky filled ribbon bodies + luminous edge caustics
            + "    float dy1 = abs(yc - sway1);\n"
            + "    float dy2 = abs(yc - sway2);\n"
            + "    float dy3 = abs(yc - sway3);\n"
            + "    float fill1 = (1.0 - smoothstep(max(amp1 * 0.12, 0.01), amp1 + 0.10, dy1)) * env1;\n"
            + "    float fill2 = (1.0 - smoothstep(max(amp2 * 0.12, 0.01), amp2 + 0.11, dy2)) * env2;\n"
            + "    float fill3 = (1.0 - smoothstep(max(amp3 * 0.12, 0.01), amp3 + 0.10, dy3)) * env3;\n"
            + "    float rd1 = abs(dy1 - amp1 * 0.72) / 0.065;\n"
            + "    float rd2 = abs(dy2 - amp2 * 0.72) / 0.065;\n"
            + "    float rd3 = abs(dy3 - amp3 * 0.72) / 0.065;\n"
            + "    float rimWave1 = exp(-(rd1 * rd1)) * env1 * endTaper * reveal;\n"
            + "    float rimWave2 = exp(-(rd2 * rd2)) * env2 * endTaper * reveal;\n"
            + "    float rimWave3 = exp(-(rd3 * rd3)) * env3 * endTaper * reveal;\n"
            // Soft volumetric ambient bloom around the whole wave band
            + "    float waveBand = (0.14 + 0.40 * max(env1, max(env2, env3))) * endTaper;\n"
            + "    float auraD = yc / max(waveBand + 0.14, 0.12);\n"
            + "    float aura = exp(-0.5 * auraD * auraD) * reveal * (0.35 + 0.65 * endTaper);\n"
            // Crisp Breeno palette colors per lobe
            + "    float3 col1 = mix(float3(0.06, 0.76, 1.00), float3(0.28, 0.96, 1.00), 0.35 + 0.35 * sin(ph + u * 5.0));\n"
            + "    float3 col2 = mix(float3(0.56, 0.38, 1.00), float3(0.96, 0.36, 0.92), 0.45 + 0.35 * sin(ph * 0.9 + 1.5));\n"
            + "    float3 col3 = mix(float3(1.00, 0.46, 0.42), float3(1.00, 0.88, 0.36), 0.50 + 0.30 * cos(ph * 0.8 + 0.6));\n"
            + "    float3 ribbonCol = spec * aura * 0.48\n"
            + "        + col1 * (fill1 * 0.72 + rimWave1 * 0.55)\n"
            + "        + col2 * (fill2 * 0.76 + rimWave2 * 0.58)\n"
            + "        + col3 * (fill3 * 0.72 + rimWave3 * 0.54);\n"
            // Blazing white-hot horizontal center filament + specular nodes at crest peaks
            + "    float coreY = (sway1 + sway2 + sway3) * 0.25;\n"
            + "    float coreWidth = 0.042 + 0.040 * max(env1, max(env2, env3));\n"
            + "    float coreD = max(abs(yc - coreY) / coreWidth, 0.0001);\n"
            + "    float core = exp(-pow(coreD, 1.75)) * reveal * (0.32 + 0.68 * endTaper);\n"
            + "    float thinD = abs(yc - coreY) / 0.028;\n"
            + "    float thinLine = exp(-(thinD * thinD)) * reveal * smoothstep(0.0, 0.08, u) * (1.0 - smoothstep(0.92, 1.0, u));\n"
            + "    ribbonCol += mix(spec, float3(1.0), 0.68) * core * 0.92;\n"
            + "    ribbonCol += float3(1.0) * thinLine * 0.72;\n"
            // Iridescent glowing inner wall bloom hugging the rounded pill border
            + "    float px = max(uDensity, 1.0);\n"
            + "    float wallFalloff = exp(-edgeDist / (11.0 * px));\n"
            + "    float topBotBias = 0.55 + 0.45 * abs(yc);\n"
            + "    float3 wallGlow = spec * wallFalloff * topBotBias * (0.30 + 0.08 * sin(ph * 0.9 + u * 4.0)) * ease;\n"
            // Razor-sharp glass-fiber iridescent outer rim stroke (brighter white sheen on top/bottom)
            + "    float borderPx = 1.35 * px;\n"
            + "    float rimLine = (1.0 - smoothstep(max(borderPx - 0.5, 0.1), borderPx + 0.9, edgeDist)) * ease;\n"
            + "    float rimSheen = 0.52 + 0.48 * pow(max(abs(yc), 0.0001), 1.4);\n"
            + "    float3 rimCol = mix(spec, float3(1.0), 0.48 * rimSheen) * rimLine * 1.05;\n"
            // Subtle crisp inner highlight line just inside the border
            + "    float innerD = (edgeDist - 2.0 * px) / (1.8 * px);\n"
            + "    float innerLine = exp(-(innerD * innerD)) * ease;\n"
            + "    float3 innerHighlight = spec * innerLine * 0.34;\n"
            + "    float3 glow = (ribbonCol * ease) + wallGlow + rimCol + innerHighlight;\n"
            // Tone-map bright additive peaks gracefully so hues stay rich and never clip ugly
            + "    glow = glow / (1.0 + glow * 0.24);\n"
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
            float phase) {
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
                    && drawAgsl(canvas, width, height, cornerRadiusPx, density, progress, phase)) {
                return;
            }
            drawCanvasFallback(canvas, width, height, cornerRadiusPx, density, progress, phase);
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
            float phase) {
        RuntimeShader shader = obtainShader();
        if (shader == null) return false;
        synchronized (LOCK) {
            shader.setFloatUniform("uSize", width, height);
            shader.setFloatUniform("uRadius", cornerRadiusPx);
            shader.setFloatUniform("uPhase", phase);
            shader.setFloatUniform("uProgress", progress);
            shader.setFloatUniform("uDensity", density);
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
                    compiledShader = new RuntimeShader(BREENO_WAVE_AGSL);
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
     * Pre-API 33 / software-canvas fallback matching the cyan -> violet -> gold Breeno ribbon look.
     */
    private static void drawCanvasFallback(
            Canvas canvas,
            int width,
            int height,
            float cornerRadiusPx,
            float density,
            float progress,
            float phase) {
        float inv = 1f - Math.max(0f, Math.min(1f, progress));
        float ease = 1f - inv * inv * inv;
        float cy = height * 0.5f;
        float r = Math.min(cornerRadiusPx, Math.min(width, height) * 0.5f);
        float shift = (float) Math.sin(phase * 0.55f) * width * 0.08f;

        LinearGradient spectrum = new LinearGradient(
                shift, 0f, width + shift, 0f,
                SPECTRUM_COLORS, SPECTRUM_POS, Shader.TileMode.CLAMP);

        // 1. Dark obsidian glass backdrop
        FALLBACK_RECT.set(0f, 0f, width, height);
        FALLBACK_FILL.setColor(Color.argb(Math.round(ease * 228f), 8, 9, 14));
        canvas.drawRoundRect(FALLBACK_RECT, r, r, FALLBACK_FILL);

        // 2. Soft horizontal ambient ribbon glow
        FALLBACK_GLOW.setShader(spectrum);
        FALLBACK_GLOW.setAlpha(Math.round(ease * 95f));
        float halfSpan = (width * 0.5f) * ease;
        float glowH = height * 0.34f;
        FALLBACK_RECT.set(width * 0.5f - halfSpan, cy - glowH, width * 0.5f + halfSpan, cy + glowH);
        canvas.drawRoundRect(FALLBACK_RECT, glowH, glowH, FALLBACK_GLOW);

        // 3. Three overlapping tapered silk lobes
        FALLBACK_RIBBON.setShader(spectrum);
        FALLBACK_RIBBON.setStyle(Paint.Style.FILL);
        drawFallbackLobe(canvas, width, height, ease, phase, 0.28f, 0.19f, 0.34f, 0.0f, Math.round(ease * 165f));
        drawFallbackLobe(canvas, width, height, ease, phase, 0.54f, 0.17f, 0.38f, 1.9f, Math.round(ease * 180f));
        drawFallbackLobe(canvas, width, height, ease, phase, 0.77f, 0.17f, 0.32f, 3.8f, Math.round(ease * 165f));

        // 4. White-hot center core filament
        float coreLeft = width * 0.5f - halfSpan * 0.96f;
        float coreRight = width * 0.5f + halfSpan * 0.96f;
        FALLBACK_CORE.setStyle(Paint.Style.STROKE);
        FALLBACK_CORE.setStrokeCap(Paint.Cap.ROUND);
        FALLBACK_CORE.setStrokeWidth(Math.max(1.8f, 2.6f * density));
        FALLBACK_CORE.setColor(Color.argb(Math.round(ease * 225f), 255, 255, 255));
        canvas.drawLine(coreLeft, cy, coreRight, cy, FALLBACK_CORE);

        // 5. Inner glowing wall stroke + crisp iridescent border rim
        FALLBACK_RIM.setShader(spectrum);
        FALLBACK_RIM.setStyle(Paint.Style.STROKE);
        float innerHalf = 4f * density;
        FALLBACK_RECT.set(innerHalf, innerHalf, width - innerHalf, height - innerHalf);
        FALLBACK_RIM.setStrokeWidth(8f * density);
        FALLBACK_RIM.setAlpha(Math.round(ease * 70f));
        canvas.drawRoundRect(FALLBACK_RECT, Math.max(0f, r - innerHalf), Math.max(0f, r - innerHalf), FALLBACK_RIM);

        float strokeHalf = 0.9f * density;
        FALLBACK_RECT.set(strokeHalf, strokeHalf, width - strokeHalf, height - strokeHalf);
        FALLBACK_RIM.setStrokeWidth(1.8f * density);
        FALLBACK_RIM.setAlpha(Math.round(ease * 235f));
        canvas.drawRoundRect(FALLBACK_RECT, Math.max(0f, r - strokeHalf), Math.max(0f, r - strokeHalf), FALLBACK_RIM);
    }

    private static void drawFallbackLobe(
            Canvas canvas,
            int width,
            int height,
            float ease,
            float phase,
            float centerFrac,
            float sigmaFrac,
            float ampFrac,
            float phaseOffset,
            int alpha) {
        if (alpha <= 2) return;
        float cy = height * 0.5f;
        float center = centerFrac + 0.055f * (float) Math.sin(phase * 0.7f + phaseOffset);
        float pulse = 0.74f + 0.26f * (float) Math.sin(phase * 1.45f + phaseOffset);
        float maxAmp = height * ampFrac * pulse * ease;
        int steps = 20;

        FALLBACK_PATH.rewind();
        for (int i = 0; i <= steps; i++) {
            float u = i / (float) steps;
            float x = u * width;
            float d = (u - center) / sigmaFrac;
            float env = (float) Math.exp(-0.5 * d * d);
            float taper = Math.min(1f, Math.min(u, 1f - u) / 0.16f);
            float sway = (float) Math.sin(u * 9.0 - phase * 1.8 + phaseOffset) * height * 0.03f;
            float y = cy + sway - maxAmp * env * taper;
            if (i == 0) FALLBACK_PATH.moveTo(x, y);
            else FALLBACK_PATH.lineTo(x, y);
        }
        for (int i = steps; i >= 0; i--) {
            float u = i / (float) steps;
            float x = u * width;
            float d = (u - center) / sigmaFrac;
            float env = (float) Math.exp(-0.5 * d * d);
            float taper = Math.min(1f, Math.min(u, 1f - u) / 0.16f);
            float sway = (float) Math.sin(u * 9.0 - phase * 1.8 + phaseOffset) * height * 0.03f;
            float y = cy + sway + maxAmp * env * taper;
            FALLBACK_PATH.lineTo(x, y);
        }
        FALLBACK_PATH.close();
        FALLBACK_RIBBON.setAlpha(alpha);
        canvas.drawPath(FALLBACK_PATH, FALLBACK_RIBBON);
    }
}
