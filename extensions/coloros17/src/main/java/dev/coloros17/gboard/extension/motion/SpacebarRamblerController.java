package dev.coloros17.gboard.extension.motion;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import java.lang.ref.WeakReference;

import dev.coloros17.gboard.extension.drawable.CouiGlassKeyDrawable;
import dev.coloros17.gboard.extension.runtime.ColorOs17KeyboardRuntime;
import dev.coloros17.gboard.extension.theme.ColorOs17Prefs;

/**
 * Coordinates holding the spacebar to activate Rambler / voice input and drives the live
 * 7-bar ColorOS waveform animation inside the spacebar keycap itself.
 *
 * <p>Short taps still type a space normally, and horizontal drags beyond touch slop cancel
 * the hold timer so Gboard's spacebar cursor control continues working without interference.
 */
public final class SpacebarRamblerController implements Choreographer.FrameCallback {
    private static final SpacebarRamblerController INSTANCE = new SpacebarRamblerController();

    private static final long MIN_HOLD_MS = 350L;
    private static final long MAX_HOLD_MS = 550L;
    private static final long TRIGGER_GRACE_MS = 1800L;
    private static final long VOICE_POLL_INTERVAL_MS = 140L;
    private static final float FADE_IN_SPEED = 3.4f;   // ~295ms silky bloom-in
    private static final float FADE_OUT_SPEED = 3.2f;  // ~310ms silky retract
    private static final float PHASE_SPEED_RAD = 3.5f; // graceful flowing ribbon speed

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable holdRunnable = this::onHoldTimeout;

    // Hold-gesture state
    private boolean holdArmed;
    private boolean holdTriggered;
    private boolean dispatchingSynthetic;
    private float downRawX;
    private float downRawY;
    private float touchSlopPx;
    private int activePointerId = MotionEvent.INVALID_POINTER_ID;
    private WeakReference<View> armedInputViewRef;
    private WeakReference<View> armedSpacebarRef;

    // Waveform animation state (zero Choreographer overhead when idle)
    private WeakReference<View> animInputViewRef;
    private WeakReference<View> animSpacebarRef;
    private WeakReference<CouiGlassKeyDrawable> animDrawableRef;
    private boolean voiceDetectedActive;
    private boolean frameScheduled;
    private long triggerGraceUntilMs;
    private long lastVoicePollMs;
    private long lastFrameNanos;
    private float activeProgress;
    private float wavePhase;

    private SpacebarRamblerController() {
    }

    public static SpacebarRamblerController get() {
        return INSTANCE;
    }

    public boolean isDispatchingSynthetic() {
        return dispatchingSynthetic;
    }

    /**
     * Inspects InputView touch events. Returns {@code true} only after hold-to-Rambler has
     * fired for the current touch gesture so trailing MOVE/UP events cannot type a space or
     * open Gboard's language picker.
     */
    public boolean onInputViewTouchEvent(View inputView, MotionEvent event) {
        if (dispatchingSynthetic || inputView == null || event == null) {
            return false;
        }
        Context context = inputView.getContext();
        if (!ColorOs17Prefs.isUserUnlocked(context)) {
            cancelHold();
            return false;
        }
        ColorOs17Prefs.Config cfg = ColorOs17Prefs.snapshot(context);
        if (!cfg.enabled || !cfg.spacebarWaveformEnabled) {
            cancelHold();
            holdTriggered = false;
            return false;
        }

        int action = event.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                cancelHold();
                holdTriggered = false;
                if (event.getPointerCount() != 1) {
                    return false;
                }
                float rx = event.getRawX();
                float ry = event.getRawY();
                View spacebar = ColorOs17KeyboardRuntime.findSpacebarViewAt(inputView, rx, ry);
                if (spacebar == null) {
                    return false;
                }
                downRawX = rx;
                downRawY = ry;
                activePointerId = event.getPointerId(0);
                touchSlopPx = resolveTouchSlop(context);
                armedInputViewRef = new WeakReference<>(inputView);
                armedSpacebarRef = new WeakReference<>(spacebar);
                holdArmed = true;
                long holdMs = Math.max(MIN_HOLD_MS,
                        Math.min(MAX_HOLD_MS, ViewConfiguration.getLongPressTimeout()));
                handler.postDelayed(holdRunnable, holdMs);
                return false;
            }

            case MotionEvent.ACTION_POINTER_DOWN:
                if (holdArmed) {
                    cancelHold();
                    return false;
                }
                return holdTriggered;

            case MotionEvent.ACTION_MOVE: {
                if (holdTriggered) {
                    return true;
                }
                if (!holdArmed) {
                    return false;
                }
                if (event.getPointerCount() > 1) {
                    cancelHold();
                    return false;
                }
                float dx = event.getRawX() - downRawX;
                float dy = event.getRawY() - downRawY;
                if ((dx * dx + dy * dy) > (touchSlopPx * touchSlopPx)) {
                    // User is sliding cursor across the spacebar; let Gboard handle it normally.
                    cancelHold();
                }
                return false;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                cancelHold();
                if (holdTriggered) {
                    holdTriggered = false;
                    activePointerId = MotionEvent.INVALID_POINTER_ID;
                    DampedSpringEngine.get().releaseAllPressed();
                    return true;
                }
                activePointerId = MotionEvent.INVALID_POINTER_ID;
                return false;
            }

            default:
                return holdTriggered;
        }
    }

    /**
     * Synchronizes the spacebar waveform animation with Gboard's detected voice/Rambler state.
     * Called from ColorOs17KeyboardRuntime when styling the spacebar.
     */
    public void syncVoiceState(View inputView, View spacebar, boolean voiceActive, boolean featureEnabled) {
        if (!featureEnabled || spacebar == null) {
            reset();
            return;
        }
        if (inputView != null) {
            animInputViewRef = new WeakReference<>(inputView);
        }
        bindSpacebar(spacebar);
        voiceDetectedActive = voiceActive;

        long now = SystemClock.uptimeMillis();
        boolean shouldAnimate = voiceActive || now < triggerGraceUntilMs;
        if (shouldAnimate) {
            scheduleFrameIfNeeded();
        } else if (activeProgress > 0.002f) {
            scheduleFrameIfNeeded();
        } else {
            applyAnimStateToDrawable(0f, 0f);
        }
    }

    /**
     * Cancels any armed hold gesture and immediately stops the waveform animation
     * (called on keyboard hide, detach, or when the feature is turned off).
     */
    public void reset() {
        cancelHold();
        holdTriggered = false;
        activePointerId = MotionEvent.INVALID_POINTER_ID;
        voiceDetectedActive = false;
        triggerGraceUntilMs = 0L;
        activeProgress = 0f;
        wavePhase = 0f;
        lastFrameNanos = 0L;
        lastVoicePollMs = 0L;
        if (frameScheduled) {
            Choreographer.getInstance().removeFrameCallback(this);
            frameScheduled = false;
        }
        applyAnimStateToDrawable(0f, 0f);
        animDrawableRef = null;
        animSpacebarRef = null;
        animInputViewRef = null;
    }

    private void onHoldTimeout() {
        if (!holdArmed) return;
        holdArmed = false;

        View inputView = armedInputViewRef != null ? armedInputViewRef.get() : null;
        View spacebar = armedSpacebarRef != null ? armedSpacebarRef.get() : null;
        armedInputViewRef = null;
        armedSpacebarRef = null;

        if (inputView == null || !inputView.isAttachedToWindow()) {
            return;
        }
        Context context = inputView.getContext();
        if (!ColorOs17Prefs.isUserUnlocked(context)) {
            return;
        }
        ColorOs17Prefs.Config cfg = ColorOs17Prefs.snapshot(context);
        if (!cfg.enabled || !cfg.spacebarWaveformEnabled) {
            return;
        }

        // Mark gesture as triggered so trailing MOVE/UP events are consumed without typing a space.
        holdTriggered = true;

        // Cancel Gboard's own in-progress spacebar touch to prevent the language picker popup.
        dispatchSyntheticCancel(inputView);
        DampedSpringEngine.get().releaseAllPressed();

        // Tactile confirmation for the hold activation.
        if (cfg.oplusHapticsEnabled && OplusHaptics.isSupported(context)) {
            OplusHaptics.triggerKeyTap(context);
        } else if (spacebar != null) {
            try {
                spacebar.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            } catch (Throwable ignored) {
            }
        }

        boolean wasVoiceActive = ColorOs17KeyboardRuntime.isVoiceInputActive(inputView);
        boolean triggered = triggerVoiceWithGuard(inputView);

        if (triggered && spacebar != null) {
            animInputViewRef = new WeakReference<>(inputView);
            bindSpacebar(spacebar);
            if (!wasVoiceActive) {
                voiceDetectedActive = false;
                triggerGraceUntilMs = SystemClock.uptimeMillis() + TRIGGER_GRACE_MS;
                scheduleFrameIfNeeded();
            } else {
                // Toggled off an already-active Rambler session; let poll settle animation cleanly.
                triggerGraceUntilMs = 0L;
                lastVoicePollMs = 0L;
                scheduleFrameIfNeeded();
            }
        }
    }

    private boolean triggerVoiceWithGuard(View inputView) {
        boolean prev = dispatchingSynthetic;
        dispatchingSynthetic = true;
        try {
            return ColorOs17KeyboardRuntime.triggerRamblerVoiceInput(inputView);
        } catch (Throwable ignored) {
            return false;
        } finally {
            dispatchingSynthetic = prev;
        }
    }

    private void dispatchSyntheticCancel(View inputView) {
        long now = SystemClock.uptimeMillis();
        MotionEvent cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0);
        boolean prev = dispatchingSynthetic;
        dispatchingSynthetic = true;
        try {
            inputView.dispatchTouchEvent(cancel);
        } catch (Throwable ignored) {
        } finally {
            dispatchingSynthetic = prev;
            cancel.recycle();
        }
    }

    private void cancelHold() {
        if (holdArmed) {
            handler.removeCallbacks(holdRunnable);
            holdArmed = false;
        }
        armedInputViewRef = null;
        armedSpacebarRef = null;
    }

    private void bindSpacebar(View spacebar) {
        View current = animSpacebarRef != null ? animSpacebarRef.get() : null;
        if (current != spacebar) {
            animSpacebarRef = new WeakReference<>(spacebar);
        }
        Drawable bg = spacebar.getBackground();
        if (bg instanceof CouiGlassKeyDrawable glass) {
            animDrawableRef = new WeakReference<>(glass);
        }
    }

    private void scheduleFrameIfNeeded() {
        if (!frameScheduled) {
            frameScheduled = true;
            lastFrameNanos = 0L;
            Choreographer.getInstance().postFrameCallback(this);
        }
    }

    @Override
    public void doFrame(long frameTimeNanos) {
        frameScheduled = false;

        View spacebar = animSpacebarRef != null ? animSpacebarRef.get() : null;
        View inputView = animInputViewRef != null ? animInputViewRef.get() : null;
        if (spacebar == null || !spacebar.isAttachedToWindow() || spacebar.getVisibility() != View.VISIBLE) {
            reset();
            return;
        }
        Context context = spacebar.getContext();
        if (!ColorOs17Prefs.isUserUnlocked(context)) {
            reset();
            return;
        }
        ColorOs17Prefs.Config cfg = ColorOs17Prefs.snapshot(context);
        if (!cfg.enabled || !cfg.spacebarWaveformEnabled) {
            reset();
            return;
        }

        // Refresh drawable reference in case layout rebuilt the background.
        Drawable bg = spacebar.getBackground();
        if (bg instanceof CouiGlassKeyDrawable glass) {
            animDrawableRef = new WeakReference<>(glass);
        }

        long nowMs = SystemClock.uptimeMillis();
        if (inputView != null && (nowMs - lastVoicePollMs) >= VOICE_POLL_INTERVAL_MS) {
            lastVoicePollMs = nowMs;
            voiceDetectedActive = ColorOs17KeyboardRuntime.isVoiceInputActive(inputView);
            if (voiceDetectedActive && nowMs < triggerGraceUntilMs) {
                // Real active voice signal took over; no longer need initial grace window.
                triggerGraceUntilMs = 0L;
            }
        }

        float dt;
        if (lastFrameNanos == 0L) {
            dt = 1f / 60f;
        } else {
            dt = Math.min(0.05f, Math.max(0.001f, (frameTimeNanos - lastFrameNanos) / 1_000_000_000f));
        }
        lastFrameNanos = frameTimeNanos;

        boolean wantActive = voiceDetectedActive || nowMs < triggerGraceUntilMs;
        if (wantActive) {
            activeProgress = Math.min(1f, activeProgress + FADE_IN_SPEED * dt);
        } else {
            activeProgress = Math.max(0f, activeProgress - FADE_OUT_SPEED * dt);
        }

        if (activeProgress > 0.002f) {
            wavePhase += PHASE_SPEED_RAD * dt;
            if (wavePhase > 628.3185f) {
                wavePhase -= 628.3185f;
            }
            applyAnimStateToDrawable(activeProgress, wavePhase);
            scheduleFrameIfNeeded();
        } else {
            activeProgress = 0f;
            wavePhase = 0f;
            lastFrameNanos = 0L;
            applyAnimStateToDrawable(0f, 0f);
        }
    }

    private void applyAnimStateToDrawable(float progress, float phase) {
        CouiGlassKeyDrawable drawable = animDrawableRef != null ? animDrawableRef.get() : null;
        if (drawable != null) {
            drawable.setWaveformAnimState(progress, phase);
        }
    }

    private static float resolveTouchSlop(Context context) {
        float density = context.getResources().getDisplayMetrics().density;
        float minPx = 10f * density;
        float maxPx = 22f * density;
        try {
            float sys = ViewConfiguration.get(context).getScaledTouchSlop();
            return Math.max(minPx, Math.min(maxPx, sys));
        } catch (Throwable ignored) {
            return 14f * density;
        }
    }
}
