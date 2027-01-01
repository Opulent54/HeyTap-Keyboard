package dev.coloros17.gboard.extension.motion;

import android.content.Context;
import android.view.MotionEvent;
import android.view.View;

import dev.coloros17.gboard.extension.runtime.ColorOs17KeyboardRuntime;
import dev.coloros17.gboard.extension.theme.ColorOs17Prefs;

/**
 * Bytecode hook entry points invoked from:
 * - SoftKeyView.setPressed(boolean)
 * - SoftKeyView.drawableHotspotChanged(float, float)
 * - InputView.dispatchTouchEvent(MotionEvent) (live screen touch tracking + stuck-key safety release)
 * - KeyboardHolder.dispatchTouchEvent(MotionEvent) (floating keyboard mode outside InputView)
 */
public final class ColorOs17MotionRuntime {
    private ColorOs17MotionRuntime() {
    }

    public static boolean onFloatingHostTouchEvent(View holderView, MotionEvent event) {
        try {
            if (holderView == null || event == null || ColorOs17KeyboardRuntime.isInsideInputView(holderView)) {
                return false;
            }
            View hostRoot = ColorOs17KeyboardRuntime.resolveFloatingHostRoot(holderView);
            return onInputViewTouchEvent(hostRoot != null ? hostRoot : holderView, event);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean onInputViewTouchEvent(View inputView, MotionEvent event) {
        try {
            if (event == null || SpacebarRamblerController.get().isDispatchingSynthetic()) {
                return false;
            }
            if (inputView != null && event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                ColorOs17KeyboardRuntime.ensureActiveOnTouch(inputView);
            }
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) {
                DampedSpringEngine.get().updateLiveTouchScreenPos(event.getRawX(), event.getRawY());
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                // Guaranteed release of every pressed key & neighbor glow the instant touch ends
                DampedSpringEngine.get().releaseAllPressed();
            }
            return SpacebarRamblerController.get().onInputViewTouchEvent(inputView, event);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void onKeyPressedChanged(View keyView, boolean pressed) {
        try {
            if (keyView == null) return;
            Context context = keyView.getContext();
            if (!ColorOs17Prefs.isUserUnlocked(context)) return;

            ColorOs17Prefs.Config cfg = ColorOs17Prefs.snapshot(context);
            if (!cfg.enabled) {
                if (keyView.getScaleX() != 1f || keyView.getScaleY() != 1f) {
                    keyView.setScaleX(1f);
                    keyView.setScaleY(1f);
                }
                return;
            }

            // Skip candidate suggestion chips that don't represent tactile keycaps
            Object tag = keyView.getTag();
            if (tag instanceof String s && s.contains(".for-candidate-key")) {
                return;
            }

            boolean spring = cfg.effectiveSpring(context);
            boolean spotlight = cfg.effectiveSpotlight(context);
            boolean neighborGlow = cfg.effectiveNeighborGlow(context);
            if (spring || spotlight || neighborGlow) {
                DampedSpringEngine.get().onKeyPress(
                        keyView, pressed, spring, spotlight, neighborGlow, cfg.springStrength);
            }

            if (pressed && cfg.oplusHapticsEnabled) {
                OplusHaptics.triggerKeyTap(context);
            }
        } catch (Throwable ignored) {
            // Never allow motion hook to fail key input
        }
    }

    public static void onKeyHotspotChanged(View keyView, float x, float y) {
        try {
            if (keyView == null) return;
            Context context = keyView.getContext();
            if (!ColorOs17Prefs.isUserUnlocked(context)) return;
            ColorOs17Prefs.Config cfg = ColorOs17Prefs.snapshot(context);
            if (!cfg.enabled || !cfg.effectiveSpotlight(context)) return;
            DampedSpringEngine.get().updateHotspot(keyView, x, y);
        } catch (Throwable ignored) {
        }
    }
}
