package dev.coloros17.gboard.extension.runtime;

import android.animation.StateListAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.DrawableWrapper;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.ImageView;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;

import dev.coloros17.gboard.extension.blur.ColorOs17BlurController;
import dev.coloros17.gboard.extension.blur.ScrollEdgeBlurController;
import dev.coloros17.gboard.extension.drawable.CouiActionKeyDrawable;
import dev.coloros17.gboard.extension.drawable.CouiGlassKeyDrawable;
import dev.coloros17.gboard.extension.drawable.CouiVectorIcons;
import dev.coloros17.gboard.extension.motion.DampedSpringEngine;
import dev.coloros17.gboard.extension.motion.SpacebarRamblerController;
import dev.coloros17.gboard.extension.shader.CouiContourShaderEngine;
import dev.coloros17.gboard.extension.theme.ColorOs17Palette;
import dev.coloros17.gboard.extension.theme.ColorOs17Prefs;
import dev.coloros17.gboard.extension.theme.CouiTypefaceLoader;

/**
 * Main UI orchestrator hooked onto Gboard's InputView and AccessPointsPanelV2 lifecycles.
 *
 * <p>Applies live frosted-glass panel blur, AGSL contour keycaps, Monet Enter styling, ColorOS
 * outline icons and system typography, sub-panel glass theming (Toolbox, Emoji, Text Editing,
 * One-Handed), and cached neighbor key lookup for proximity glow animations.
 */
public final class ColorOs17KeyboardRuntime {
    private static final String DOCKED_ROOT_TAG = ".keyboard-base-area.keyboard-outline";
    private static final String FLOATING_ROOT_TAG = ".keyboard-base-area";
    private static final long HIDE_GRACE_MS = 450L;

    private static final int KIND_SURFACE = 1;
    private static final int KIND_LETTER_KEY = 2;
    private static final int KIND_MODIFIER_KEY = 4;
    private static final int KIND_SPACE_KEY = 8;
    private static final int KIND_ACTION_KEY = 16;
    private static final int KIND_CIRCLE_PILL = 32;
    private static final int KIND_CHIP = 64;
    private static final int KIND_ACTION_FG = 128;
    private static final int KIND_HIDE_DECOR = 256;
    private static final int KIND_SOFTEN_VOICE_RING = 512;
    private static final int KIND_MENU_PILL = 1024;
    private static final int KIND_SELECTABLE_CIRCLE = 2048;
    private static final int KIND_EXPRESSION_TAB = 4096;
    private static final int KIND_SEARCH_CARD = 8192;
    private static final int KIND_SOFTEN_DIVIDER = 16384;

    private static final WeakHashMap<View, SessionState> SESSIONS = new WeakHashMap<>();
    private static final WeakHashMap<View, ViewTreeObserver.OnGlobalLayoutListener> PANEL_HOOKS = new WeakHashMap<>();
    private static WeakReference<SessionState> activeSessionRef;
    private static volatile WeakReference<Object> modeManagerRef;

    private ColorOs17KeyboardRuntime() {
    }

    /**
     * Returns {@code true} if {@code view} is hosted inside Gboard's docked {@code InputView}.
     */
    public static boolean isInsideInputView(View view) {
        if (view == null) return false;
        android.view.ViewParent p = view.getParent();
        for (int depth = 0; depth < 24 && p != null; depth++) {
            if (p.getClass().getName().endsWith(".InputView")) {
                return true;
            }
            p = p.getParent();
        }
        return false;
    }

    /**
     * Resolves the floating keyboard's {@code .keyboard-base-area} FrameLayout ancestor from a
     * {@code KeyboardHolder} hosted outside {@code InputView}.
     */
    public static View resolveFloatingHostRoot(View holder) {
        if (holder == null) return null;
        View cur = holder;
        for (int depth = 0; depth < 8 && cur != null; depth++) {
            Object tag = cur.getTag();
            if (tag instanceof String s && (FLOATING_ROOT_TAG.equals(s) || DOCKED_ROOT_TAG.equals(s))) {
                return cur;
            }
            if (cur.getParent() instanceof View pv) {
                cur = pv;
            } else {
                break;
            }
        }
        return holder.getParent() instanceof View pv ? pv : holder;
    }

    public static void onFloatingHostAttached(View holder) {
        try {
            if (holder == null || isInsideInputView(holder)) return;
            View hostRoot = resolveFloatingHostRoot(holder);
            if (hostRoot == null) return;
            onInputViewAttached(hostRoot);
        } catch (Throwable ignored) {
        }
    }

    public static void onFloatingHostDetached(View holder) {
        try {
            if (holder == null || isInsideInputView(holder)) return;
            View hostRoot = resolveFloatingHostRoot(holder);
            if (hostRoot == null) return;
            onInputViewDetached(hostRoot);
        } catch (Throwable ignored) {
        }
    }

    public static void onFloatingHostWindowVisibilityChanged(View holder, int visibility) {
        try {
            if (holder == null || isInsideInputView(holder)) return;
            View hostRoot = resolveFloatingHostRoot(holder);
            if (hostRoot == null) return;
            onInputViewWindowVisibilityChanged(hostRoot, visibility);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Ultra-cheap guard called on ACTION_DOWN so a missed window-visibility callback can never
     * leave the keyboard stuck in Gboard's default layout.
     */
    public static void ensureActiveOnTouch(View inputView) {
        try {
            if (inputView == null || !inputView.isAttachedToWindow()) return;
            SessionState state = SESSIONS.get(inputView);
            if (state == null || state.hiding || state.vto == null || !state.vto.isAlive()) {
                onInputViewAttached(inputView);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void onAccessPointsPanelAttached(View panelView) {
        try {
            if (panelView == null) return;
            ensurePanelLayoutHook(panelView);
            styleAccessPointsPanel(panelView);
            panelView.post(() -> styleAccessPointsPanel(panelView));
        } catch (Throwable ignored) {
        }
    }

    public static void onAccessPointsPanelVisibilityChanged(View panelView, int visibility) {
        try {
            if (panelView == null || visibility != View.VISIBLE) return;
            ensurePanelLayoutHook(panelView);
            styleAccessPointsPanel(panelView);
            panelView.post(() -> styleAccessPointsPanel(panelView));
        } catch (Throwable ignored) {
        }
    }

    private static void ensurePanelLayoutHook(View panelView) {
        if (PANEL_HOOKS.containsKey(panelView)) return;
        try {
            ViewTreeObserver vto = panelView.getViewTreeObserver();
            if (vto == null || !vto.isAlive()) return;
            ViewTreeObserver.OnGlobalLayoutListener listener = () -> {
                try {
                    if (panelView.isAttachedToWindow() && panelView.getVisibility() == View.VISIBLE) {
                        styleAccessPointsPanel(panelView);
                    }
                } catch (Throwable ignored) {
                }
            };
            vto.addOnGlobalLayoutListener(listener);
            PANEL_HOOKS.put(panelView, listener);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Themes Gboard's toolbox overflow menu (AccessPointsPanelV2) in matching frosted glass pills.
     */
    private static void styleAccessPointsPanel(View panelView) {
        try {
            if (panelView == null || !panelView.isAttachedToWindow()) return;
            Context context = panelView.getContext();
            if (!ColorOs17Prefs.isUserUnlocked(context)) return;
            ColorOs17Prefs.Config cfg = ColorOs17Prefs.snapshot(context);
            if (!cfg.enabled) return;

            ColorOs17Palette palette = ColorOs17Palette.resolve(context, cfg);
            float density = context.getResources().getDisplayMetrics().density;
            boolean keyContour = cfg.contourEnabled && cfg.keyContourEnabled;
            float lineAlpha = keyContour ? palette.keyContourLineAlpha * 0.95f : 0f;
            float glowAlpha = keyContour ? palette.keyInnerGlowAlpha * 0.90f : 0f;
            Typeface tf = cfg.oppoFontEnabled ? CouiTypefaceLoader.getKeyTypeface() : null;

            // Make panel & immediate opaque wrapper transparent so the blurred keyboard glass shows through.
            panelView.setBackgroundColor(Color.TRANSPARENT);
            if (panelView.getParent() instanceof View parentView
                    && !(parentView.getTag() instanceof String s && s.contains(".keyboard-base-area"))) {
                Drawable pbg = parentView.getBackground();
                if (pbg != null && !(pbg instanceof ColorDrawable cd && cd.getColor() == Color.TRANSPARENT)) {
                    parentView.setBackgroundColor(Color.TRANSPARENT);
                }
            }

            if (panelView instanceof ViewGroup vg) {
                stylePanelTreeRecursive(vg, palette, cfg, tf, density, lineAlpha, glowAlpha);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void stylePanelTreeRecursive(
            ViewGroup group,
            ColorOs17Palette palette,
            ColorOs17Prefs.Config cfg,
            Typeface tf,
            float density,
            float lineAlpha,
            float glowAlpha) {
        for (int i = 0, c = group.getChildCount(); i < c; i++) {
            View child = group.getChildAt(i);
            if (child.getVisibility() != View.VISIBLE) continue;
            String cls = child.getClass().getName();
            if (cls.endsWith(".SoftKeyView") || cls.endsWith(".AccessPointsBarItemSoftKeyView")) {
                if (child.getWidth() > 0 && child.getHeight() > 0) {
                    clearPanelPillChildrenBg(child);
                    child.setBackgroundTintList(null);
                    Drawable cur = child.getBackground();
                    CouiGlassKeyDrawable glass;
                    if (cur instanceof CouiGlassKeyDrawable existing) {
                        glass = existing;
                    } else {
                        Rect inset = new Rect();
                        int pad = Math.round(3f * density);
                        inset.set(pad, pad, pad, pad);
                        Rect origPad = new Rect();
                        boolean hasPad = cur != null && cur.getPadding(origPad);
                        glass = new CouiGlassKeyDrawable(
                                cur, CouiGlassKeyDrawable.ROLE_CHIP, density, inset, origPad, hasPad);
                        child.setBackground(glass);
                    }
                    glass.updateStyle(
                            palette.chipFill,
                            palette.modifierActivatedFill,
                            999f,
                            lineAlpha,
                            glowAlpha,
                            palette.dark,
                            palette.keyShadowColor,
                            false,
                            palette.configVersion);
                    stylePanelTextAndIcons(child, palette, cfg, tf);
                }
                continue;
            }
            if (child.getBackground() != null
                    && !(child.getBackground() instanceof ColorDrawable cd && cd.getColor() == Color.TRANSPARENT)) {
                child.setBackgroundColor(Color.TRANSPARENT);
            }
            if (child instanceof ViewGroup sub) {
                stylePanelTreeRecursive(sub, palette, cfg, tf, density, lineAlpha, glowAlpha);
            }
        }
    }

    private static void clearPanelPillChildrenBg(View root) {
        if (!(root instanceof ViewGroup vg)) return;
        for (int i = 0, c = vg.getChildCount(); i < c; i++) {
            View ch = vg.getChildAt(i);
            if (ch.getBackground() != null) {
                ch.setBackgroundColor(Color.TRANSPARENT);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && ch.getForeground() != null) {
                ch.setForeground(null);
            }
            if (ch instanceof ViewGroup sub) {
                clearPanelPillChildrenBg(sub);
            }
        }
    }

    private static void stylePanelTextAndIcons(
            View view,
            ColorOs17Palette palette,
            ColorOs17Prefs.Config cfg,
            Typeface tf) {
        if (view instanceof TextView tv) {
            if (tf != null && tv.getTypeface() != tf) {
                tv.setTypeface(tf);
            }
            tv.setTextColor(palette.primaryText);
        } else if (view instanceof ImageView img) {
            if (cfg.writingToolsGradientEnabled && isWritingToolsIcon(img)) {
                float density = img.getResources().getDisplayMetrics().density;
                Drawable cur = img.getDrawable();
                if (!(cur instanceof CouiVectorIcons.CouiIconDrawable existing
                        && existing.getIconType() == CouiVectorIcons.ICON_WRITING_TOOLS_GRADIENT)) {
                    img.clearColorFilter();
                    img.setImageTintList(null);
                    img.setImageDrawable(CouiVectorIcons.create(
                            CouiVectorIcons.ICON_WRITING_TOOLS_GRADIENT, density, palette.primaryText, 23f));
                }
                return;
            }
            img.setImageTintList(ColorStateList.valueOf(palette.primaryText));
            img.setColorFilter(palette.primaryText, PorterDuff.Mode.SRC_IN);
        } else if (view instanceof ViewGroup vg) {
            for (int i = 0, c = vg.getChildCount(); i < c; i++) {
                stylePanelTextAndIcons(vg.getChildAt(i), palette, cfg, tf);
            }
        }
    }

    public static void onInputViewAttached(View inputView) {
        try {
            if (inputView == null) return;
            SessionState state = getOrCreateSession(inputView);
            activeSessionRef = new WeakReference<>(state);
            cancelPendingCleanup(state);
            state.hiding = false;
            state.structureDirty = true;
            installObservers(inputView, state);
            applyIfReady(inputView, state);
        } catch (Throwable ignored) {
        }
    }

    public static void onInputViewDetached(View inputView) {
        try {
            if (inputView == null) return;
            DampedSpringEngine.get().resetAll();
            SpacebarRamblerController.get().reset();
            SessionState state = SESSIONS.remove(inputView);
            if (state != null) {
                state.scrollEdgeBlur.detachAll();
                teardownSession(inputView, state);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void onInputViewWindowVisibilityChanged(View inputView, int visibility) {
        try {
            if (inputView == null) return;
            if (visibility == View.VISIBLE) {
                SessionState state = getOrCreateSession(inputView);
                activeSessionRef = new WeakReference<>(state);
                cancelPendingCleanup(state);
                state.hiding = false;
                state.structureDirty = true;
                state.appliedConfigVersion = -1; // refresh Monet / theme on every keyboard open
                installObservers(inputView, state);
                applyIfReady(inputView, state);
            } else {
                DampedSpringEngine.get().resetAll();
                SpacebarRamblerController.get().reset();
                SessionState state = SESSIONS.get(inputView);
                if (state != null) {
                    state.scrollEdgeBlur.detachAll();
                    scheduleHideGrace(inputView, state);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Ultra-fast cached neighbor lookup called by DampedSpringEngine on key press.
     * Iterates the already-discovered key targets (~35 views, zero hierarchy traversal) to find
     * adjacent keys within radiusPx of the touch point.
     */
    public static void collectNeighborKeyViews(
            View pressedKey,
            float touchScreenX,
            float touchScreenY,
            float radiusPx,
            List<View> out) {
        SessionState state = activeSessionRef != null ? activeSessionRef.get() : null;
        if (state == null || state.hiding) return;

        int keyMask = KIND_LETTER_KEY | KIND_MODIFIER_KEY | KIND_SPACE_KEY | KIND_ACTION_KEY;
        int[] loc = new int[2];
        float rSq = radiusPx * radiusPx;
        for (int i = 0, n = state.targets.size(); i < n; i++) {
            TaggedTarget t = state.targets.get(i);
            if ((t.kind & keyMask) == 0) continue;
            View v = t.view.get();
            if (v == null || v == pressedKey || !v.isAttachedToWindow() || v.getVisibility() != View.VISIBLE) {
                continue;
            }
            // Skip if v is a child inside pressedKey (e.g. .space_bar or .keytop.for-action-key)
            if (isDescendantOf(v, pressedKey) || isDescendantOf(pressedKey, v)) continue;
            int w = v.getWidth();
            int h = v.getHeight();
            if (w <= 0 || h <= 0) continue;
            v.getLocationOnScreen(loc);
            // Measure distance from touch point to closest point on key rect (more accurate for wide keys).
            float closestX = Math.max(loc[0], Math.min(touchScreenX, loc[0] + w));
            float closestY = Math.max(loc[1], Math.min(touchScreenY, loc[1] + h));
            float dx = closestX - touchScreenX;
            float dy = closestY - touchScreenY;
            if (dx * dx + dy * dy <= rSq) {
                out.add(v);
            }
        }
    }

    /**
     * Returns the visible spacebar view containing the given screen coordinates, or {@code null}.
     */
    public static View findSpacebarViewAt(View inputView, float rawX, float rawY) {
        SessionState state = inputView != null ? SESSIONS.get(inputView) : null;
        if (state == null) {
            state = activeSessionRef != null ? activeSessionRef.get() : null;
        }
        if (state == null || state.hiding) return null;

        int[] loc = new int[2];
        for (int i = 0, n = state.targets.size(); i < n; i++) {
            TaggedTarget t = state.targets.get(i);
            if (t.kind != KIND_SPACE_KEY) continue;
            View v = t.view.get();
            if (v == null || !v.isAttachedToWindow() || v.getVisibility() != View.VISIBLE) continue;
            int w = v.getWidth();
            int h = v.getHeight();
            if (w <= 0 || h <= 0) continue;
            v.getLocationOnScreen(loc);
            if (rawX >= loc[0] && rawX <= loc[0] + w && rawY >= loc[1] && rawY <= loc[1] + h) {
                return v;
            }
        }
        return null;
    }

    /**
     * Returns {@code true} when Gboard appears to be actively listening for voice / Rambler input.
     */
    public static boolean isVoiceInputActive(View inputView) {
        if (inputView == null || !inputView.isAttachedToWindow() || inputView.getVisibility() != View.VISIBLE) {
            return false;
        }
        return hasActiveVoiceIndicator(inputView);
    }

    private static boolean hasActiveVoiceIndicator(View view) {
        if (view == null || view.getVisibility() != View.VISIBLE) return false;
        Object rawTag = view.getTag();
        if (rawTag instanceof String tag) {
            if (tag.contains(".voice-active-mic-circle")
                    || tag.contains(".for-sticky-mic")
                    || tag.contains(".for-voice-ring-animation")
                    || tag.contains(".for-voice-animation")) {
                return view.getWidth() > 0 && view.getHeight() > 0;
            }
            if (tag.contains(".icon.for-header-icon.for-mic") && view instanceof ImageView img) {
                String desc = resolveKeyContentDescription(img);
                if (desc.contains("listening") || desc.contains("stop") || desc.contains("pause")) {
                    return true;
                }
            }
        }
        if (view instanceof ViewGroup group) {
            for (int i = 0, c = group.getChildCount(); i < c; i++) {
                if (hasActiveVoiceIndicator(group.getChildAt(i))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Captures Gboard's live {@code AccessoryInputModeManager} instance so Rambler can be
     * toggled directly via {@code LAUNCH_JETSON_IME (-10217)} even when the toolbar mic button
     * has been removed or unpinned.
     */
    public static void registerModeManager(Object modeManager) {
        if (modeManager != null) {
            modeManagerRef = new WeakReference<>(modeManager);
        }
    }

    /**
     * Rewritten at patch time to invoke the dispatcher getter on {@code AccessoryInputModeManager}
     * (or its declaring superclass). Returns {@code null} when unpatched.
     */
    static Object getDispatcherFromModeManagerHost(Object modeManager) {
        return null;
    }

    private static final int KEYCODE_LAUNCH_VOICE_IME = -10042;
    private static final int KEYCODE_LAUNCH_JETSON_IME = -10217;
    private static final int KEYCODE_RAMBLER_DOWN = -10225;
    private static final int KEYCODE_RAMBLER_UP = -10224;

    /**
     * Rewritten at patch time to construct {@code KeyData(keyCode, null, "", Integer.MAX_VALUE)},
     * wrap it into an {@code Event} (optionally tagged with {@code VoiceImeUtils}'s sentinel
     * source), and dispatch it through Gboard's extension event consumer (falling back to the
     * dispatcher's void send method if unavailable). Returns {@code true} only when an extension
     * consumed the event (or the fallback sent it). Returns {@code false} when unpatched.
     */
    static boolean dispatchVoiceKeyCodeHost(Object dispatcher, int keyCode, boolean withSentinel) {
        return false;
    }

    private static boolean dispatchDirectRamblerEvent() {
        try {
            WeakReference<Object> ref = modeManagerRef;
            Object modeManager = ref != null ? ref.get() : null;
            if (modeManager == null) {
                return false;
            }
            Object dispatcher = getDispatcherFromModeManagerHost(modeManager);
            if (dispatcher == null) {
                return false;
            }
            // 1. Rambler v1 (ad_activation_type == 1): LAUNCH_JETSON_IME (-10217) + sentinel.
            if (dispatchVoiceKeyCodeHost(dispatcher, KEYCODE_LAUNCH_JETSON_IME, true)) {
                return true;
            }
            // 2. Rambler v2 (ad_activation_type == 2, used by jasonwu1994/Gboard-patches):
            //    RAMBLER_DOWN (-10225) starts (or arms stop), immediate RAMBLER_UP (-10224)
            //    keeps hands-free listening (< 1000ms) or completes the stop toggle.
            if (dispatchVoiceKeyCodeHost(dispatcher, KEYCODE_RAMBLER_DOWN, false)) {
                dispatchVoiceKeyCodeHost(dispatcher, KEYCODE_RAMBLER_UP, false);
                return true;
            }
            // 3. Fallback: Standard Voice dictation via LAUNCH_VOICE_IME (-10042).
            return dispatchVoiceKeyCodeHost(dispatcher, KEYCODE_LAUNCH_VOICE_IME, false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Activates or toggles Rambler / voice dictation when the spacebar is held:
     * <ol>
     *   <li>If a visible right-side toolbar mic button is present, taps it synthetically so both
     *       Standard Voice and Rambler keep stock behavior.</li>
     *   <li>Otherwise (e.g. mic removed from the toolbar), dispatches {@code LAUNCH_JETSON_IME
     *       (-10217)} directly through Gboard's captured {@code AccessoryInputModeManager}
     *       dispatcher.</li>
     *   <li>As a last resort, invokes {@code performClick()} on a hidden/unpinned mic view inside
     *       {@code InputView}.</li>
     * </ol>
     */
    public static boolean triggerRamblerVoiceInput(View inputView) {
        if (inputView == null || !inputView.isAttachedToWindow()) return false;
        SessionState state = SESSIONS.get(inputView);
        View target = findMicTriggerTarget(inputView, state);
        if (target != null && target.isAttachedToWindow() && target.getVisibility() == View.VISIBLE) {
            View tapTarget = resolveSoftKeyAncestor(target);
            if (dispatchSyntheticTap(inputView, tapTarget)) {
                return true;
            }
            try {
                if (tapTarget.performClick()) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }

        // Toolbar mic is absent/unpinned or tap failed — dispatch Rambler directly.
        if (dispatchDirectRamblerEvent()) {
            return true;
        }

        // Last-resort fallback: trigger a hidden/unpinned mic view if one exists in the hierarchy.
        View hiddenTarget = findHiddenMicTriggerTarget(inputView);
        if (hiddenTarget != null) {
            View clickTarget = resolveSoftKeyAncestor(hiddenTarget);
            try {
                return clickTarget.performClick();
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private static View findMicTriggerTarget(View inputView, SessionState state) {
        int screenW = inputView.getResources().getDisplayMetrics().widthPixels;
        int[] loc = new int[2];

        // 1. Prefer cached right-side mic icon canary when it's visibly attached and not a close button.
        if (state != null && state.micIconCanary != null) {
            ImageView canary = state.micIconCanary.get();
            if (isValidRightSideMicCandidate(canary, screenW, loc)) {
                return canary;
            }
        }

        // 2. Fall back to scanning visible views for the right-side mic / active sticky-mic button.
        View[] best = new View[1];
        int[] bestPriority = new int[]{-1};
        scanForMicTrigger(inputView, screenW, loc, best, bestPriority);
        return best[0];
    }

    private static View findHiddenMicTriggerTarget(View inputView) {
        View[] best = new View[1];
        int[] bestPriority = new int[]{-1};
        scanForHiddenMicTrigger(inputView, best, bestPriority);
        return best[0];
    }

    private static void scanForHiddenMicTrigger(View view, View[] best, int[] bestPriority) {
        if (view == null) return;
        Object rawTag = view.getTag();
        String tag = rawTag instanceof String s ? s : "";
        if (!tag.isEmpty()) {
            String desc = resolveKeyContentDescription(view);
            boolean isClose = desc.contains("close") || desc.contains("cancel") || desc.contains("dismiss");
            if (!isClose) {
                int priority = -1;
                if (tag.contains(".icon.for-header-icon.for-mic")) {
                    priority = 4;
                } else if (tag.contains(".background-icon.for-sticky-mic")
                        || tag.contains(".voice-active-mic-circle")) {
                    priority = 3;
                } else if (tag.contains(".background-icon.for-mic")) {
                    priority = 2;
                }
                if (priority > bestPriority[0]) {
                    bestPriority[0] = priority;
                    best[0] = view;
                }
            }
        }
        if (view instanceof ViewGroup group) {
            for (int i = 0, c = group.getChildCount(); i < c; i++) {
                scanForHiddenMicTrigger(group.getChildAt(i), best, bestPriority);
            }
        }
    }

    private static boolean isValidRightSideMicCandidate(View v, int screenW, int[] loc) {
        if (v == null || !v.isAttachedToWindow() || v.getVisibility() != View.VISIBLE) return false;
        if (v.getWidth() <= 0 || v.getHeight() <= 0) return false;
        String desc = resolveKeyContentDescription(v);
        if (desc.contains("close") || desc.contains("cancel") || desc.contains("dismiss")) return false;
        v.getLocationOnScreen(loc);
        return screenW <= 0 || (loc[0] + v.getWidth() * 0.5f) >= (screenW * 0.5f);
    }

    private static void scanForMicTrigger(View view, int screenW, int[] loc, View[] best, int[] bestPriority) {
        if (view == null || view.getVisibility() != View.VISIBLE) return;
        Object rawTag = view.getTag();
        String tag = rawTag instanceof String s ? s : "";
        if (!tag.isEmpty() && view.getWidth() > 0 && view.getHeight() > 0) {
            int priority = -1;
            if (tag.contains(".icon.for-header-icon.for-mic")) {
                if (isValidRightSideMicCandidate(view, screenW, loc)) {
                    priority = 4;
                }
            } else if (tag.contains(".background-icon.for-sticky-mic")
                    || tag.contains(".voice-active-mic-circle")) {
                if (isValidRightSideMicCandidate(view, screenW, loc)) {
                    priority = 3;
                }
            } else if (tag.contains(".background-icon.for-mic")) {
                if (isValidRightSideMicCandidate(view, screenW, loc)) {
                    priority = 2;
                }
            }
            if (priority > bestPriority[0]) {
                bestPriority[0] = priority;
                best[0] = view;
            }
        }
        // Fallback content-description match when tags differ across layouts/versions.
        if (bestPriority[0] < 2 && view.getWidth() > 0 && view.getHeight() > 0
                && (view instanceof ImageView || view.isClickable())) {
            String desc = resolveKeyContentDescription(view);
            if ((desc.contains("voice") || desc.contains("mic") || desc.contains("dictat") || desc.contains("rambl"))
                    && isValidRightSideMicCandidate(view, screenW, loc)) {
                bestPriority[0] = 1;
                best[0] = view;
            }
        }
        if (view instanceof ViewGroup group) {
            for (int i = 0, c = group.getChildCount(); i < c; i++) {
                scanForMicTrigger(group.getChildAt(i), screenW, loc, best, bestPriority);
            }
        }
    }

    private static View resolveSoftKeyAncestor(View view) {
        View cur = view;
        View bestClickable = view;
        for (int depth = 0; depth < 5 && cur != null; depth++) {
            String cls = cur.getClass().getName();
            if (cls.endsWith(".SoftKeyView")) {
                return cur;
            }
            if (cur.isClickable() || cur.hasOnClickListeners()) {
                bestClickable = cur;
            }
            if (cur.getParent() instanceof View parent) {
                cur = parent;
            } else {
                break;
            }
        }
        return bestClickable;
    }

    private static boolean dispatchSyntheticTap(View inputView, View target) {
        int[] inLoc = new int[2];
        int[] tLoc = new int[2];
        inputView.getLocationOnScreen(inLoc);
        target.getLocationOnScreen(tLoc);
        float cx = (tLoc[0] - inLoc[0]) + target.getWidth() * 0.5f;
        float cy = (tLoc[1] - inLoc[1]) + target.getHeight() * 0.5f;
        if (cx < 0f || cy < 0f || cx > inputView.getWidth() || cy > inputView.getHeight()) {
            return false;
        }
        long downTime = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, cx, cy, 0);
        MotionEvent up = MotionEvent.obtain(downTime, downTime + 16L, MotionEvent.ACTION_UP, cx, cy, 0);
        try {
            boolean handledDown = inputView.dispatchTouchEvent(down);
            boolean handledUp = inputView.dispatchTouchEvent(up);
            return handledDown || handledUp;
        } catch (Throwable ignored) {
            return false;
        } finally {
            down.recycle();
            up.recycle();
        }
    }

    private static boolean isDescendantOf(View child, View possibleAncestor) {
        if (child == null || possibleAncestor == null) return false;
        android.view.ViewParent p = child.getParent();
        for (int depth = 0; depth < 4 && p != null; depth++) {
            if (p == possibleAncestor) return true;
            p = p.getParent();
        }
        return false;
    }

    private static SessionState getOrCreateSession(View inputView) {
        SessionState state = SESSIONS.get(inputView);
        if (state == null) {
            state = new SessionState();
            state.observedInputView = inputView;
            SESSIONS.put(inputView, state);
        }
        return state;
    }

    private static void installObservers(View inputView, SessionState state) {
        ViewTreeObserver vto = inputView.getViewTreeObserver();
        if (state.vto != vto) {
            detachPreDraw(state);
            ViewTreeObserver.OnPreDrawListener preDraw = () -> {
                try {
                    if (!state.hiding) {
                        boolean needsRelayout = applyIfReady(inputView, state);
                        updateKitchenClipBounds(state);
                        updateScrollClipBounds(state);
                        if (needsRelayout && state.preDrawSkipCount < 1) {
                            state.preDrawSkipCount++;
                            return false;
                        }
                        state.preDrawSkipCount = 0;
                    }
                } catch (Throwable ignored) {
                }
                return true;
            };
            ViewTreeObserver.OnGlobalLayoutListener globalLayout = () -> state.structureDirty = true;
            vto.addOnPreDrawListener(preDraw);
            vto.addOnGlobalLayoutListener(globalLayout);
            state.vto = vto;
            state.preDrawListener = preDraw;
            state.globalLayoutListener = globalLayout;
        }
        if (state.layoutListener == null) {
            View.OnLayoutChangeListener layout = (v, l, t, r, b, ol, ot, or, ob) -> {
                state.structureDirty = true;
                try {
                    if (v.isAttachedToWindow() && v.isShown()
                            && (state.hiding || state.vto == null || !state.vto.isAlive())) {
                        state.hiding = false;
                        cancelPendingCleanup(state);
                        installObservers(v, state);
                    }
                } catch (Throwable ignored) {
                }
            };
            inputView.addOnLayoutChangeListener(layout);
            state.layoutListener = layout;
        }
    }

    private static boolean applyIfReady(View inputView, SessionState state) {
        if (!inputView.isAttachedToWindow()) return false;
        Context context = inputView.getContext();
        if (!ColorOs17Prefs.isUserUnlocked(context)) return false;

        ColorOs17Prefs.Config cfg = ColorOs17Prefs.snapshot(context);
        if (!cfg.enabled) {
            if (state.wasApplied) {
                restoreAllVisuals(state);
                state.wasApplied = false;
            }
            return false;
        }

        ColorOs17Palette palette = ColorOs17Palette.resolve(context, cfg);

        // Fast steady-state check: skip work on idle typing frames.
        View cachedRoot = state.keyboardRoot != null ? state.keyboardRoot.get() : null;
        boolean canaryStale = false;
        TextView canary = state.tintCanary != null ? state.tintCanary.get() : null;
        if (canary == null || !canary.isAttachedToWindow()
                || canary.getCurrentTextColor() != palette.primaryText) {
            canaryStale = true;
        }
        if (!canaryStale) {
            TextView switchCanary = state.switchKeyCanary != null ? state.switchKeyCanary.get() : null;
            if (switchCanary != null && switchCanary.isAttachedToWindow()
                    && switchCanary.getCurrentTextColor() != palette.primaryText) {
                canaryStale = true;
            }
        }
        if (!canaryStale) {
            TextView candCanary = state.candidateCanary != null ? state.candidateCanary.get() : null;
            if (candCanary != null && candCanary.isAttachedToWindow()
                    && candCanary.getCurrentTextColor() != palette.primaryText) {
                canaryStale = true;
            }
        }
        if (!canaryStale) {
            ImageView iconCanary = state.iconTintCanary != null ? state.iconTintCanary.get() : null;
            if (iconCanary != null && iconCanary.isAttachedToWindow()
                    && !(iconCanary.getDrawable() instanceof CouiVectorIcons.CouiIconDrawable)
                    && iconCanary.getColorFilter() == null) {
                canaryStale = true;
            }
        }
        if (!canaryStale) {
            View headerPill = state.headerPillCanary != null ? state.headerPillCanary.get() : null;
            if (headerPill != null && headerPill.isAttachedToWindow()
                    && !(headerPill.getBackground() instanceof CouiGlassKeyDrawable)) {
                canaryStale = true;
            }
        }
        if (!canaryStale && cfg.oppoIconsEnabled) {
            ImageView micCanary = state.micIconCanary != null ? state.micIconCanary.get() : null;
            if (micCanary != null && micCanary.isAttachedToWindow()
                    && !(micCanary.getDrawable() instanceof CouiVectorIcons.CouiIconDrawable)) {
                canaryStale = true;
            }
            if (!canaryStale) {
                ImageView entryCanary = state.entryIconCanary != null ? state.entryIconCanary.get() : null;
                if (entryCanary != null && entryCanary.isAttachedToWindow()
                        && !(entryCanary.getDrawable() instanceof CouiVectorIcons.CouiIconDrawable)) {
                    canaryStale = true;
                }
            }
            if (!canaryStale) {
                ImageView shiftCanary = state.shiftIconCanary != null ? state.shiftIconCanary.get() : null;
                if (shiftCanary != null && shiftCanary.isAttachedToWindow()
                        && !(shiftCanary.getDrawable() instanceof CouiVectorIcons.CouiIconDrawable)) {
                    canaryStale = true;
                }
            }
            if (!canaryStale) {
                ImageView actionCanary = state.actionIconCanary != null ? state.actionIconCanary.get() : null;
                if (actionCanary != null && actionCanary.isAttachedToWindow()
                        && !(actionCanary.getDrawable() instanceof CouiVectorIcons.CouiIconDrawable)) {
                    canaryStale = true;
                }
            }
            if (!canaryStale) {
                TextView caseCanary = state.letterCaseCanary != null ? state.letterCaseCanary.get() : null;
                if (caseCanary != null && caseCanary.isAttachedToWindow()) {
                    boolean nowUpper = isTextViewUppercase(caseCanary);
                    if (nowUpper != state.appliedLettersUppercase) {
                        canaryStale = true;
                    }
                }
            }
            // If Gboard swapped out the toolbar entry/mic icon (leaving canary null or detached)
            // while the header area is visible, periodically rescan so default 4-dots/mic never stick.
            if (!canaryStale) {
                View header = state.mainHeaderArea != null ? state.mainHeaderArea.get() : null;
                boolean headerVisible = header != null && header.isAttachedToWindow()
                        && header.getVisibility() == View.VISIBLE && header.getWidth() > 0;
                boolean entryMissing = (state.entryIconCanary == null
                        || state.entryIconCanary.get() == null
                        || !state.entryIconCanary.get().isAttachedToWindow());
                boolean micMissing = (state.micIconCanary == null
                        || state.micIconCanary.get() == null
                        || !state.micIconCanary.get().isAttachedToWindow());
                if (headerVisible && (entryMissing || micMissing)) {
                    long nowMs = SystemClock.uptimeMillis();
                    if (nowMs - state.lastMissingCanaryScanMs >= 250L) {
                        state.lastMissingCanaryScanMs = nowMs;
                        canaryStale = true;
                    }
                }
            }
        }

        float fastDensity = context.getResources().getDisplayMetrics().density;
        boolean navCurrent = cachedRoot != null
                && state.blurController.isNavStateCurrent(inputView, cachedRoot, cfg, palette, fastDensity);

        if (!state.structureDirty
                && !canaryStale
                && navCurrent
                && cachedRoot != null
                && cachedRoot.isAttachedToWindow()
                && cachedRoot.getVisibility() == View.VISIBLE
                && state.appliedConfigVersion == cfg.version
                && state.appliedDark == palette.dark
                && state.appliedAccent == palette.enterAccent
                && state.appliedEnterMode == cfg.enterAccentMode
                && state.appliedSidePaddingDp == cfg.sidePaddingDp
                && state.appliedKeyGapDp == cfg.keyGapDp
                && state.appliedFontScalePct == cfg.keyFontScalePct
                && state.appliedRootW == cachedRoot.getWidth()
                && state.appliedRootH == cachedRoot.getHeight()
                && state.appliedInputW == inputView.getWidth()
                && state.appliedInputH == inputView.getHeight()
                && state.appliedInputPadBottom == inputView.getPaddingBottom()) {
            return false;
        }

        View root = findKeyboardRoot(inputView);
        if (root == null || root.getWidth() <= 0 || root.getHeight() <= 0) {
            if (state.wasApplied && ++state.missingRootFrames >= 6) {
                state.blurController.clearAll();
                restoreFloatingScrollRows(state);
                state.keyboardRoot = null;
                state.wasApplied = false;
                state.missingRootFrames = 0;
            }
            return false;
        }
        state.missingRootFrames = 0;
        boolean isDocked = DOCKED_ROOT_TAG.equals(root.getTag());
        float density = fastDensity;

        if (!isDocked) {
            // Remove Gboard's stock 1dp floating border foreground (res/Mns.xml) so our
            // 4-corner CouiPanelContourDrawable renders cleanly without a double outline.
            clearRedundantForeground(root, state);
            if (state.extendedRootBottomPx > 0) {
                restoreFloatingScrollRows(state);
            }
        }

        if (state.appliedDark != palette.dark || state.appliedConfigVersion != cfg.version) {
            CouiContourShaderEngine.clearCache();
        }

        // 1. Apply backdrop blur, rounded top panel outline, seamless nav bar & top contour rim
        state.blurController.apply(inputView, root, isDocked, cfg, palette, density);

        // 2. Discover & style inner surfaces, keycaps, toolbar pills, Enter button, Toolbox menu, icons & font
        if (state.structureDirty || canaryStale || cachedRoot != root) {
            discoverTargets(inputView, root, state, density);
            state.structureDirty = false;
        }
        boolean layoutChanged = applyTargets(root, state, cfg, palette, density);

        state.keyboardRoot = new WeakReference<>(root);
        state.appliedConfigVersion = cfg.version;
        state.appliedDark = palette.dark;
        state.appliedAccent = palette.enterAccent;
        state.appliedEnterMode = cfg.enterAccentMode;
        state.appliedSidePaddingDp = cfg.sidePaddingDp;
        state.appliedKeyGapDp = cfg.keyGapDp;
        state.appliedFontScalePct = cfg.keyFontScalePct;
        state.appliedRootW = root.getWidth();
        state.appliedRootH = root.getHeight();
        state.appliedInputW = inputView.getWidth();
        state.appliedInputH = inputView.getHeight();
        state.appliedInputPadBottom = inputView.getPaddingBottom();
        state.wasApplied = true;
        return layoutChanged;
    }

    private static void discoverTargets(View inputView, View root, SessionState state, float density) {
        state.targets.clear();
        state.wrapperClearTargets.clear();
        state.bodyAreas.clear();
        state.scrollablePanels.clear();
        state.accessPointsBar = null;
        state.mainHeaderArea = null;
        collectTargets(root, root, state, density);
        if (inputView != null && inputView != root) {
            collectOverlayPanels(inputView, root, state, density);
        }
    }

    /**
     * Scans visible siblings of .keyboard-base-area inside InputView (such as AccessPointsPanelV2
     * and one-handed side controls) so overlay panels match the frosted glass theme.
     */
    private static void collectOverlayPanels(View view, View skipSubtree, SessionState state, float density) {
        if (view == null || view == skipSubtree || view.getVisibility() != View.VISIBLE) return;
        if (ScrollEdgeBlurController.isScrollableCandidate(view, density)) {
            state.scrollablePanels.add(new WeakReference<>((ViewGroup) view));
        }
        Object rawTag = view.getTag();
        if (rawTag instanceof String tag) {
            if (hasToken(tag, ".side-frame-button")) {
                state.targets.add(new TaggedTarget(view, tag, KIND_CIRCLE_PILL));
                return;
            }
            if (hasToken(tag, ".expression-search-container")) {
                state.targets.add(new TaggedTarget(view, tag, KIND_SEARCH_CARD));
                return;
            }
            if (hasToken(tag, ".search-candidate-divider")) {
                state.targets.add(new TaggedTarget(view, tag, KIND_SOFTEN_DIVIDER));
                return;
            }
            if (hasToken(tag, ".expression-search-result-box")
                    || hasToken(tag, ".expression-search-result-box-tablet")
                    || hasToken(tag, ".expression-search-box")) {
                state.targets.add(new TaggedTarget(view, tag, KIND_CHIP));
            }
        }
        String clsName = view.getClass().getName();
        if (clsName.endsWith(".AccessPointsPanelV2")
                || clsName.endsWith(".AccessPointsPanelViewPager")
                || clsName.endsWith(".AccessPointsPanelViewPage")
                || clsName.endsWith(".AccessPointsPanelEditPage")) {
            state.targets.add(new TaggedTarget(view, ".access-points-panel", KIND_SURFACE));
            if (view instanceof ViewGroup panelVg) {
                collectAccessPointsPanelTargets(panelVg, state, density);
            }
            return;
        }
        if (view instanceof ViewGroup vg) {
            for (int i = 0, c = vg.getChildCount(); i < c; i++) {
                collectOverlayPanels(vg.getChildAt(i), skipSubtree, state, density);
            }
        }
    }

    private static void collectTargets(View view, View keyboardRoot, SessionState state, float density) {
        if (view == null || view.getVisibility() != View.VISIBLE) return;

        // Detect vertically scrollable expression/clipboard panels for progressive scroll edge blur.
        if (ScrollEdgeBlurController.isScrollableCandidate(view, density)) {
            state.scrollablePanels.add(new WeakReference<>((ViewGroup) view));
        }

        // Detect Gboard's unobfuscated AccessPointsBar for right-aligned ColorOS 17 toolbar layout
        String clsName = view.getClass().getName();
        if (view instanceof ViewGroup vg && clsName.endsWith(".AccessPointsBar")) {
            state.accessPointsBar = new WeakReference<>(vg);
        }
        // Always treat expression footer/header navigation containers as transparent inner surfaces.
        if (clsName.endsWith(".FixedHeightNavigationRow")
                || clsName.endsWith(".ScrollableNavigationView")) {
            state.targets.add(new TaggedTarget(view, ".navbar.for-expression", KIND_SURFACE));
        }

        // Detect Gboard's Toolbox Overflow Menu (AccessPointsPanelV2: Settings, Sticker, GIF, Theme,
        // One-handed, Text editing, Edit button) so the entire menu matches our ColorOS 17 glass theme!
        if (clsName.endsWith(".AccessPointsPanelV2")
                || clsName.endsWith(".AccessPointsPanelViewPager")
                || clsName.endsWith(".AccessPointsPanelViewPage")
                || clsName.endsWith(".AccessPointsPanelEditPage")) {
            state.targets.add(new TaggedTarget(view, ".access-points-panel", KIND_SURFACE));
            if (view instanceof ViewGroup panelVg) {
                collectAccessPointsPanelTargets(panelVg, state, density);
            }
            return;
        }

        int startIndex = state.targets.size();
        if (view instanceof ViewGroup group) {
            for (int i = 0, count = group.getChildCount(); i < count; i++) {
                collectTargets(group.getChildAt(i), keyboardRoot, state, density);
            }
        }
        Object rawTag = view.getTag();
        if (rawTag instanceof String tag) {
            if ((tag.equals(".keyboard-header-area") || tag.startsWith(".keyboard-header-area."))
                    && view.getHeight() > 0 && view.getHeight() < Math.round(120f * density)) {
                state.mainHeaderArea = new WeakReference<>(view);
            }
            if (tag.equals(".keyboard-body-area") || tag.startsWith(".keyboard-body-area.")) {
                state.bodyAreas.add(new WeakReference<>(view));
            }
            int kind = classifyTag(tag, view == keyboardRoot);
            if (kind != 0) {
                if (kind == KIND_HIDE_DECOR || kind == KIND_SOFTEN_VOICE_RING
                        || kind == KIND_SOFTEN_DIVIDER || kind == KIND_SEARCH_CARD) {
                    state.targets.add(new TaggedTarget(view, tag, kind));
                    return;
                }
                boolean isKeyContainer = (kind & (KIND_LETTER_KEY | KIND_MODIFIER_KEY | KIND_SPACE_KEY
                        | KIND_ACTION_KEY | KIND_CIRCLE_PILL | KIND_CHIP
                        | KIND_SELECTABLE_CIRCLE | KIND_EXPRESSION_TAB)) != 0;
                if (isKeyContainer && hasKeyDescendant(state.targets, startIndex)) {
                    if (view.getBackground() != null) {
                        state.wrapperClearTargets.add(new WeakReference<>(view));
                    }
                    return;
                }
                if (kind == KIND_ACTION_KEY && view instanceof ImageView
                        && (view.getWidth() < 32 || view.getHeight() < 32)) {
                    return;
                }
                boolean isNonActionKey = (kind & (KIND_LETTER_KEY | KIND_MODIFIER_KEY | KIND_SPACE_KEY
                        | KIND_CIRCLE_PILL | KIND_CHIP
                        | KIND_SELECTABLE_CIRCLE | KIND_EXPRESSION_TAB)) != 0;
                if (isNonActionKey && isSoftKeyWrapper(view) && view.getBackground() == null) {
                    return;
                }
                state.targets.add(new TaggedTarget(view, tag, kind));
            }
        }
    }

    private static void collectAccessPointsPanelTargets(ViewGroup group, SessionState state, float density) {
        if (ScrollEdgeBlurController.isScrollableCandidate(group, density)) {
            state.scrollablePanels.add(new WeakReference<>(group));
        }
        for (int i = 0, c = group.getChildCount(); i < c; i++) {
            View child = group.getChildAt(i);
            if (child.getVisibility() != View.VISIBLE) continue;
            String cls = child.getClass().getName();
            if (cls.endsWith(".SoftKeyView") || cls.endsWith(".AccessPointsBarItemSoftKeyView")) {
                if (child.getWidth() > 0 && child.getHeight() > 0) {
                    state.targets.add(new TaggedTarget(child, ".access-points-panel-pill", KIND_MENU_PILL));
                }
                continue;
            }
            if (child.getBackground() != null) {
                state.targets.add(new TaggedTarget(child, ".access-points-panel-bg", KIND_SURFACE));
            }
            if (child instanceof ViewGroup sub) {
                collectAccessPointsPanelTargets(sub, state, density);
            }
        }
    }

    private static void clearAllBackgroundAndForegroundForChildren(View root, SessionState state) {
        if (!(root instanceof ViewGroup vg)) return;
        for (int i = 0, c = vg.getChildCount(); i < c; i++) {
            View child = vg.getChildAt(i);
            clearAllBackgroundAndForeground(child, state);
            if (child instanceof ViewGroup sub) {
                clearAllBackgroundAndForegroundForChildren(sub, state);
            }
        }
    }

    private static boolean isSoftKeyWrapper(View view) {
        String name = view.getClass().getName();
        return name.endsWith(".SoftKeyView") || name.endsWith(".EnterSoftKeyView")
                || name.endsWith(".ShadowedSoftKeyView") || name.endsWith(".SplittableSoftKeyView")
                || name.endsWith(".AccessPointsBarItemSoftKeyView");
    }

    private static boolean hasKeyDescendant(List<TaggedTarget> list, int fromIndex) {
        int mask = KIND_LETTER_KEY | KIND_MODIFIER_KEY | KIND_SPACE_KEY
                | KIND_ACTION_KEY | KIND_CIRCLE_PILL | KIND_CHIP
                | KIND_SELECTABLE_CIRCLE | KIND_EXPRESSION_TAB;
        for (int i = fromIndex, n = list.size(); i < n; i++) {
            if ((list.get(i).kind & mask) != 0) return true;
        }
        return false;
    }

    private static int classifyTag(String tag, boolean isRoot) {
        if (tag == null || tag.isEmpty()) return 0;
        if (hasToken(tag, ".for-candidate-key")) return 0;

        // Soften harsh 1dp search card divider into a subtle translucent hairline.
        if (hasToken(tag, ".search-candidate-divider")) {
            return KIND_SOFTEN_DIVIDER;
        }

        // Hide stock horizontal header/body dividers & opaque mic-protection discs.
        if (tag.contains(".divider.horizontal")
                || tag.equals(".background-icon.for-mic-protection")
                || tag.startsWith(".background-icon.for-mic-protection.")
                || tag.equals(".background.text-editing-separator")
                || tag.startsWith(".background.text-editing-separator.")) {
            return KIND_HIDE_DECOR;
        }

        // Soften active voice-mic pulse rings so they do not stack harshly over circular glass pills.
        if (tag.equals(".voice-active-mic-circle")
                || tag.startsWith(".voice-active-mic-circle.")
                || tag.contains(".for-voice-ring-animation")) {
            return KIND_SOFTEN_VOICE_RING;
        }

        // Action / Enter key background or keytop
        if (hasToken(tag, ".for-action-key") || hasToken(tag, ".for-action-key-holder")) {
            if (tag.contains(".icon.") || tag.startsWith(".icon")) {
                return KIND_ACTION_FG;
            }
            return KIND_ACTION_KEY;
        }

        // Search card containers (Emoji / Tenor GIF / Stickers search CardView + container).
        if (hasToken(tag, ".expression-search-container")) {
            return KIND_SEARCH_CARD;
        }

        // Inner surfaces (header/body/candidates/expression footer) stay transparent over backdrop blur.
        if (!isRoot && isInnerSurfaceTag(tag)) {
            return KIND_SURFACE;
        }

        // Top toolbar circular buttons, back buttons, mic pills, and one-handed side controls.
        if (tag.equals(".access-point-menu-icon")
                || tag.startsWith(".access-point-menu-icon.")
                || tag.equals(".access-point-entry-menu-icon")
                || tag.startsWith(".access-point-entry-menu-icon.")
                || tag.equals(".access-point-bar-item-ripple-background")
                || tag.startsWith(".access-point-bar-item-ripple-background.")
                || tag.equals(".icon.for-access-point-icon")
                || tag.startsWith(".icon.for-access-point-icon.")
                || hasToken(tag, ".access-point-item-background")
                || tag.equals(".background-icon.for-mic")
                || tag.startsWith(".background-icon.for-mic.")
                || tag.equals(".background-icon.for-sticky-mic")
                || tag.startsWith(".background-icon.for-sticky-mic.")
                || tag.equals(".nav_back_key")
                || tag.startsWith(".nav_back_key.")
                || tag.equals(".writing-tools-back-button")
                || tag.startsWith(".writing-tools-back-button.")
                || hasToken(tag, ".side-frame-button")) {
            return KIND_CIRCLE_PILL;
        }

        // Emoji / expression header category circles (rendered only when selected).
        if (tag.equals(".icon.for-category-key")
                || tag.startsWith(".icon.for-category-key.")
                || tag.equals(".expression-category-item-tablet")
                || tag.startsWith(".expression-category-item-tablet.")
                || tag.equals(".expression-category-item-cn")
                || tag.startsWith(".expression-category-item-cn.")) {
            return KIND_SELECTABLE_CIRCLE;
        }

        // Expression bottom footer tabs (Emoji, GIF, Sticker, Emoticon, Star) & Backspace button
        if (tag.equals(".scrollable-expression-tab")
                || tag.startsWith(".scrollable-expression-tab.")
                || tag.equals(".expression-navigation-del-button")
                || tag.startsWith(".expression-navigation-del-button.")) {
            return KIND_EXPRESSION_TAB;
        }

        // Spacebar
        if (tag.equals(".space_bar") || tag.startsWith(".space_bar.")
                || hasToken(tag, ".for-space-bar")) {
            return KIND_SPACE_KEY;
        }

        // Modifier keys (Shift, Backspace, ?123, Symbols, Globe, Comma, Period)
        if (tag.startsWith(".keytop") && (hasToken(tag, ".dark")
                || hasToken(tag, ".for-modifier-key")
                || hasToken(tag, ".for-capslock-key")
                || hasToken(tag, ".for-capslock-key-holder"))) {
            return KIND_MODIFIER_KEY;
        }

        // Standard alphanumeric keycaps
        if (tag.equals(".keytop") || tag.startsWith(".keytop.")) {
            if (hasToken(tag, ".transparent") || hasToken(tag, ".for-action-key-holder")) {
                return 0;
            }
            return KIND_LETTER_KEY;
        }

        // Suggestion chips, Undo pill, Translate language pills, clipboard cards & Text Editing tiles
        if (hasToken(tag, ".bg-chip-item-suggestion")
                || hasToken(tag, ".bg-chip-item-suggestion-widget")
                || hasToken(tag, ".keyboard-clipboard-item")
                || tag.equals(".expression-search-box")
                || tag.startsWith(".expression-search-box.")
                || hasToken(tag, ".expression-search-result-box")
                || hasToken(tag, ".expression-search-result-box-tablet")
                || tag.startsWith(".translate.language.bg")
                || tag.startsWith(".translate.language.panel.bg")
                || tag.equals(".keyboard-textediting-btn-bg")
                || tag.startsWith(".keyboard-textediting-btn-bg.")
                || tag.equals(".keyboard-textediting-function-btn-bg")
                || tag.startsWith(".keyboard-textediting-function-btn-bg.")
                || tag.equals(".background.text-editing-selected-key")
                || tag.startsWith(".background.text-editing-selected-key.")) {
            return KIND_CHIP;
        }

        return 0;
    }

    private static boolean isInnerSurfaceTag(String tag) {
        return tag.contains(".keyboard-header-area")
                || tag.contains(".keyboard-body-area")
                || tag.startsWith(".candidates-area")
                || tag.contains(".expression-header")
                || tag.contains(".navbar.for-expression")
                || tag.contains(".expression-keyboard-background");
    }

    private static boolean hasToken(String tag, String token) {
        return tag.equals(token) || tag.endsWith(token) || tag.contains(token + ".");
    }

    private static boolean applyTargets(
            View root,
            SessionState state,
            ColorOs17Prefs.Config cfg,
            ColorOs17Palette palette,
            float density) {
        float keyRadiusPx = cfg.keyCornerDp * density;
        boolean keyContour = cfg.contourEnabled && cfg.keyContourEnabled;
        float keyLine = keyContour ? palette.keyContourLineAlpha : 0f;
        float keyGlow = keyContour ? palette.keyInnerGlowAlpha : 0f;
        float circleLine = keyContour ? palette.circleContourLineAlpha : 0f;
        float circleGlow = keyContour ? palette.circleInnerGlowAlpha : 0f;
        float actionLine = keyContour ? palette.actionContourLineAlpha : 0f;

        if (!cfg.oppoIconsEnabled) {
            for (Map.Entry<TextView, Float> e : state.originalTextSizes.entrySet()) {
            try {
                e.getKey().setTextSize(TypedValue.COMPLEX_UNIT_PX, e.getValue());
            } catch (Throwable ignored) {
            }
        }
        state.originalTextSizes.clear();

        restoreCustomIcons(state);
        }
        if (!cfg.oppoFontEnabled) {
            restoreTypefaces(state);
        }
        state.tintCanary = null;
        state.switchKeyCanary = null;
        state.candidateCanary = null;
        state.iconTintCanary = null;
        state.headerPillCanary = null;
        state.micIconCanary = null;
        state.entryIconCanary = null;
        state.shiftIconCanary = null;
        state.actionIconCanary = null;
        state.letterCaseCanary = null;

        boolean lettersUppercase = detectLettersUppercase(state);
        state.appliedLettersUppercase = lettersUppercase;

        // 1. Apply authentic ColorOS 17 breathing room at top & user-configurable side padding (width)
        boolean layoutChanged = applyRootTopBreathingRoom(root, density, state);
        View headerArea = state.mainHeaderArea != null ? state.mainHeaderArea.get() : null;
        if (headerArea != null && headerArea.isAttachedToWindow()) {
            layoutChanged |= applyHeaderPadding(headerArea, cfg.sidePaddingDp, density, state);
        }
        layoutChanged |= applyBodySidePadding(state, cfg.sidePaddingDp, density);

        // 2. Right-align pinned draggable tools inside AccessPointsBar next to Mic (with toolbox left)
        ViewGroup bar = state.accessPointsBar != null ? state.accessPointsBar.get() : null;
        if (bar != null && bar.isAttachedToWindow()) {
            configureAccessPointsBarAlignment(bar, cfg.rightAlignToolbar, density, state);
        }

        // 3. Clear duplicate stock backgrounds on outer SoftKeyView wrappers whose inner child is styled
        for (int i = 0, n = state.wrapperClearTargets.size(); i < n; i++) {
            View wrapper = state.wrapperClearTargets.get(i).get();
            if (wrapper == null || !wrapper.isAttachedToWindow()) continue;
            clearRedundantBackground(wrapper, state);
        }

        Typeface keyTypeface = cfg.oppoFontEnabled ? CouiTypefaceLoader.getKeyTypeface() : null;
        int iconColor = palette.primaryText;
        Map<View, Boolean> claimedPillHosts = new IdentityHashMap<>();

        boolean isDockedRoot = DOCKED_ROOT_TAG.equals(root.getTag());

        // 4. Style all targets
        for (int i = 0, n = state.targets.size(); i < n; i++) {
            TaggedTarget t = state.targets.get(i);
            View v = t.view.get();
            if (v == null || !v.isAttachedToWindow()) continue;

            switch (t.kind) {
                case KIND_HIDE_DECOR:
                    // Gboard also puts a divider tag on the container of the emoji fast access bar
                    // (.divider.horizontal.for-fast-access-bar). Fading that out would hide the whole
                    // row, so only drop the divider lines it draws as its background.
                    if (v instanceof ViewGroup decorGroup && decorGroup.getChildCount() > 0) {
                        makeInnerSurfaceTransparent(v, state);
                        break;
                    }
                    if (v.getAlpha() > 0.005f) {
                        if (!state.originalAlphas.containsKey(v)) {
                            state.originalAlphas.put(v, v.getAlpha());
                        }
                        v.setAlpha(0f);
                    }
                    break;

                case KIND_SOFTEN_DIVIDER:
                    if (v.getAlpha() > 0.16f) {
                        if (!state.originalAlphas.containsKey(v)) {
                            state.originalAlphas.put(v, v.getAlpha());
                        }
                        v.setAlpha(0.14f);
                    }
                    break;

                case KIND_SEARCH_CARD:
                    applySearchCard(v, keyRadiusPx, keyLine, keyGlow, cfg, palette,
                            keyTypeface, density, state);
                    break;

                case KIND_SOFTEN_VOICE_RING:
                    if (v.getAlpha() > 0.16f) {
                        if (!state.originalAlphas.containsKey(v)) {
                            state.originalAlphas.put(v, v.getAlpha());
                        }
                        v.setAlpha(0.14f);
                    }
                    break;

                case KIND_SURFACE:
                    if (!state.blurController.isCoexistingWithExternalBlur()) {
                        makeInnerSurfaceTransparent(v, state);
                    }
                    if (t.tag.contains(".keyboard-header-area") || t.tag.startsWith(".candidates-area")) {
                        styleHeaderDescendants(v, cfg.oppoIconsEnabled,
                                cfg.writingToolsGradientEnabled, lettersUppercase,
                                keyTypeface, iconColor, palette.secondaryText, cfg.keyGapDp, density, state);
                    }
                    break;

                case KIND_LETTER_KEY:
                    applyGlassKey(v, CouiGlassKeyDrawable.ROLE_LETTER,
                            palette.letterKeyFill, palette.modifierActivatedFill,
                            keyRadiusPx, keyLine, keyGlow, false, palette, cfg.keyGapDp, density, state);
                    styleKeyContent(v, false, lettersUppercase, cfg, keyTypeface,
                            palette.primaryText, palette.secondaryText, density, state);
                    break;

                case KIND_MODIFIER_KEY:
                    applyGlassKey(v, CouiGlassKeyDrawable.ROLE_MODIFIER,
                            palette.modifierKeyFill, palette.modifierActivatedFill,
                            keyRadiusPx, keyLine * 0.90f, keyGlow * 0.85f, false, palette, cfg.keyGapDp, density, state);
                    styleKeyContent(v, false, lettersUppercase, cfg, keyTypeface,
                            palette.primaryText, palette.secondaryText, density, state);
                    break;

                case KIND_SPACE_KEY:
                    applyGlassKey(v, CouiGlassKeyDrawable.ROLE_SPACE,
                            palette.spaceKeyFill, palette.modifierActivatedFill,
                            keyRadiusPx, keyLine, keyGlow, cfg.spacebarWaveformEnabled, palette, cfg.keyGapDp, density, state);
                    if (v.getBackground() instanceof CouiGlassKeyDrawable spaceGlass) {
                        spaceGlass.setWaveformAccentColor(palette.enterAccent);
                    }
                    SpacebarRamblerController.get().syncVoiceState(
                            state.observedInputView,
                            v,
                            cfg.spacebarWaveformEnabled && isVoiceInputActive(state.observedInputView),
                            cfg.enabled && cfg.spacebarWaveformEnabled);
                    styleKeyContent(v, true, lettersUppercase, cfg, keyTypeface,
                            palette.secondaryText, palette.secondaryText, density, state);
                    break;

                case KIND_CIRCLE_PILL: {
                    View pillTarget = resolveCirclePillTarget(v, t.tag, density);
                    if (isAlreadyClaimedPillChain(pillTarget, claimedPillHosts)) {
                        if (v != pillTarget) {
                            clearAllBackgroundAndForeground(v, state);
                        }
                        break;
                    }
                    claimedPillHosts.put(pillTarget, Boolean.TRUE);
                    clearToolbarNestedDrawables(pillTarget, t.tag, state);
                    // Voice sticky-mic uses an ImageView src solid disc; clear it so the glass circle renders cleanly.
                    if (pillTarget instanceof ImageView stickyImg
                            && t.tag.startsWith(".background-icon.for-sticky-mic")
                            && stickyImg.getDrawable() != null) {
                        if (!state.replacedImageDrawables.containsKey(stickyImg)) {
                            state.replacedImageDrawables.put(stickyImg, stickyImg.getDrawable());
                        }
                        stickyImg.setImageDrawable(null);
                    }
                    applyGlassKey(pillTarget, CouiGlassKeyDrawable.ROLE_CIRCLE_PILL,
                            palette.circlePillFill, palette.modifierActivatedFill,
                            999f, circleLine, circleGlow, false, palette, cfg.keyGapDp, density, state);
                    if (state.headerPillCanary == null
                            && (t.tag.contains(".access-point-menu-icon")
                            || t.tag.contains(".access-point-entry-menu-icon")
                            || t.tag.contains(".background-icon.for-mic"))) {
                        state.headerPillCanary = new WeakReference<>(pillTarget);
                    }
                    styleKeyContent(pillTarget, false, lettersUppercase, cfg, keyTypeface,
                            palette.primaryText, palette.secondaryText, density, state);
                    break;
                }

                case KIND_CHIP: {
                    if (t.tag.startsWith(".expression-search-box") && hasSearchCardAncestor(v)) {
                        makeInnerSurfaceTransparent(v, state);
                        clearBackgroundTint(v, state);
                        clearRedundantForeground(v, state);
                        styleSearchCardDescendants(v, keyTypeface, palette.primaryText, palette.secondaryText, state);
                        break;
                    }
                    boolean isSearchResultBox = hasToken(t.tag, ".expression-search-result-box")
                            || hasToken(t.tag, ".expression-search-result-box-tablet");
                    if (isSearchResultBox) {
                        clearRedundantForeground(v, state);
                        clearElevationAndShadow(v, state);
                    }
                    boolean isTextEdit = t.tag.startsWith(".keyboard-textediting-")
                            || t.tag.startsWith(".background.text-editing-");
                    boolean isTextEditFn = t.tag.startsWith(".keyboard-textediting-function-btn-bg")
                            || t.tag.startsWith(".background.text-editing-selected-key");
                    float chipRadius = (t.tag.startsWith(".translate.language.") || isSearchResultBox)
                            ? 999f
                            : (isTextEdit ? keyRadiusPx : Math.max(keyRadiusPx, 16f * density));
                    int chipFill = isTextEdit
                            ? (isTextEditFn ? palette.modifierKeyFill : palette.letterKeyFill)
                            : palette.chipFill;
                    applyGlassKey(v, CouiGlassKeyDrawable.ROLE_CHIP,
                            chipFill, palette.modifierActivatedFill,
                            chipRadius,
                            isTextEdit ? keyLine : keyLine * 0.9f,
                            isTextEdit ? keyGlow : keyGlow * 0.85f,
                            false, palette, cfg.keyGapDp, density, state);
                    styleKeyContent(v, false, lettersUppercase, cfg, keyTypeface,
                            palette.primaryText, palette.secondaryText, density, state);
                    break;
                }

                case KIND_SELECTABLE_CIRCLE: {
                    View pillTarget = resolveCirclePillTarget(v, t.tag, density);
                    if (isAlreadyClaimedPillChain(pillTarget, claimedPillHosts)) {
                        if (v != pillTarget) {
                            clearAllBackgroundAndForeground(v, state);
                        }
                        break;
                    }
                    claimedPillHosts.put(pillTarget, Boolean.TRUE);
                    clearToolbarNestedDrawables(pillTarget, t.tag, state);
                    applyGlassKey(pillTarget, CouiGlassKeyDrawable.ROLE_CIRCLE_PILL,
                            Color.TRANSPARENT, palette.modifierActivatedFill,
                            999f, circleLine, circleGlow, false, palette, cfg.keyGapDp, density, state);
                    boolean active = pillTarget.isSelected() || pillTarget.isActivated()
                            || v.isSelected() || v.isActivated()
                            || (pillTarget.getParent() instanceof View p && (p.isSelected() || p.isActivated()));
                    if (pillTarget.getBackground() instanceof CouiGlassKeyDrawable glass) {
                        glass.setState(pillTarget.getDrawableState());
                        if (active) {
                            glass.setForceActivated(true);
                        }
                    }
                    tintSelectableTabContent(pillTarget, palette.primaryText, palette.secondaryText, state);
                    break;
                }

                case KIND_EXPRESSION_TAB: {
                    clearRedundantForeground(v, state);
                    float tabRadius = Math.max(keyRadiusPx, 14f * density);
                    applyGlassKey(v, CouiGlassKeyDrawable.ROLE_CHIP,
                            palette.modifierKeyFill, palette.modifierActivatedFill,
                            tabRadius, keyLine * 0.95f, keyGlow * 0.90f, false, palette, cfg.keyGapDp, density, state);
                    tintSelectableTabContent(v, palette.primaryText, palette.secondaryText, state);
                    if (cfg.oppoIconsEnabled) {
                        applyOppoIconsInScope(v, iconColor, true, false, lettersUppercase, cfg.keyGapDp, density, state);
                    }
                    break;
                }

                case KIND_MENU_PILL:
                    clearAllBackgroundAndForegroundForChildren(v, state);
                    applyGlassKey(v, CouiGlassKeyDrawable.ROLE_CHIP,
                            palette.chipFill, palette.modifierActivatedFill,
                            999f, keyLine * 0.95f, keyGlow * 0.90f, false, palette, cfg.keyGapDp, density, state);
                    styleKeyContent(v, false, lettersUppercase, cfg, keyTypeface,
                            palette.primaryText, palette.secondaryText, density, state);
                    break;

                case KIND_ACTION_KEY:
                    applyActionKey(v, keyRadiusPx, keyLine, keyGlow, actionLine, cfg, palette,
                            keyTypeface, density, state);
                    break;

                case KIND_ACTION_FG:
                    tintActionForeground(v, palette.enterForeground, cfg.oppoIconsEnabled,
                            keyTypeface, density, state);
                    break;
            }
        }
        if (!isDockedRoot && root instanceof ViewGroup rootGroup) {
            styleFloatingDragChrome(rootGroup, palette, state);
        }
        if (!cfg.enabled || !cfg.spacebarWaveformEnabled) {
            SpacebarRamblerController.get().reset();
        }
        boolean hasVisibleSpacebar = hasVisibleKind(state, KIND_SPACE_KEY);
        if (isDockedRoot) {
            if (state.lastTrackedInputW != state.observedInputView.getWidth()) {
                state.lastTrackedInputW = state.observedInputView.getWidth();
                state.qwertyRootHeight = 0;
                state.qwertySpanFromBottom = 0;
                state.savedNavGapPx = 0;
            }
            if (hasVisibleSpacebar) {
                if (state.extendedRootBottomPx > 0) {
                    layoutChanged |= restoreRootBottomHeight(state);
                }
                if (root.getHeight() > Math.round(180f * density)) {
                    state.qwertyRootHeight = root.getHeight();
                    android.view.Window qWin = ColorOs17BlurController.resolveWindow(state.observedInputView);
                    View qDecor = qWin != null ? qWin.peekDecorView() : null;
                    if (qDecor == null || !qDecor.isAttachedToWindow() || qDecor.getHeight() <= 0) {
                        qDecor = state.observedInputView;
                    }
                    if (qDecor != null && qDecor.isAttachedToWindow() && qDecor.getHeight() > 0) {
                        int[] qdLoc = new int[2];
                        int[] qrLoc = new int[2];
                        qDecor.getLocationInWindow(qdLoc);
                        root.getLocationInWindow(qrLoc);
                        int span = (qdLoc[1] + qDecor.getHeight()) - qrLoc[1];
                        if (span > Math.round(180f * density) && span <= qDecor.getHeight()) {
                            state.qwertySpanFromBottom = span;
                        }
                    }
                }
            }
        }
        boolean isFullScrollPanel = isDockedRoot && cfg.enabled && !hasVisibleSpacebar && !state.scrollablePanels.isEmpty();
        state.scrollEdgeBlur.detachMissingOrDetached();
        if (isFullScrollPanel) {
            boolean enableScrollBlur = cfg.effectiveBlur(root.getContext());
            layoutChanged |= applyFloatingScrollRows(
                    root, headerArea, state, palette.panelFill, enableScrollBlur, density);
        } else {
            layoutChanged |= restoreFloatingScrollRows(state);
            if (cfg.enabled && !state.scrollablePanels.isEmpty()) {
                boolean enableScrollBlur = cfg.effectiveBlur(root.getContext());
                for (int i = 0, n = state.scrollablePanels.size(); i < n; i++) {
                    ViewGroup sv = state.scrollablePanels.get(i).get();
                    if (sv != null && sv.isAttachedToWindow() && sv.getVisibility() == View.VISIBLE) {
                        state.scrollEdgeBlur.attachOrUpdate(sv, palette.panelFill, enableScrollBlur, density);
                    }
                }
            }
        }
        return layoutChanged;
    }

    private static boolean hasVisibleKind(SessionState state, int kind) {
        for (int i = 0, n = state.targets.size(); i < n; i++) {
            TaggedTarget t = state.targets.get(i);
            if (t.kind != kind) continue;
            View v = t.view.get();
            if (v != null && v.isAttachedToWindow() && v.getVisibility() == View.VISIBLE
                    && v.getWidth() > 0 && v.getHeight() > 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Extends docked non-spacebar panels cleanly behind the floating top header row and bottom
     * dismiss/navigation bar while pinning uniform height matching QWERTY, keeping header icons
     * and labels elevated above scrolling items (including Emoji Kitchen), enforcing clipChildren
     * on each list, and keeping expression footer bars anchored at the bottom.
     */
    private static boolean applyFloatingScrollRows(
            View root,
            View headerArea,
            SessionState state,
            int panelFillArgb,
            boolean enableScrollBlur,
            float density) {
        int rootW = root.getWidth();
        int rootH = root.getHeight();
        if (rootW <= 0 || rootH <= 0) return false;

        android.view.Window window = ColorOs17BlurController.resolveWindow(state.observedInputView);
        View decor = window != null ? window.peekDecorView() : null;
        if (decor == null || !decor.isAttachedToWindow() || decor.getHeight() <= 0) {
            decor = state.observedInputView;
        }
        if (decor == null || !decor.isAttachedToWindow() || decor.getHeight() <= 0) {
            return false;
        }

        int[] decorLoc = new int[2];
        int[] rootLoc = new int[2];
        decor.getLocationInWindow(decorLoc);
        root.getLocationInWindow(rootLoc);
        int decorBot = decorLoc[1] + decor.getHeight();
        int rootTop = rootLoc[1];
        int currentRootBot = rootTop + rootH;

        int maxRootExtend = Math.round(96f * density);
        int maxTopHeaderH = Math.round(96f * density);
        int maxBotOverlap = Math.round(140f * density);
        int maxFloatH = Math.round(120f * density);
        float floatZ = 24f * density;
        float bandPadPx = 16f * density;

        // Fallback: if no .keyboard-header-area* tag was matched (e.g. Stickers res/7NI.xml uses
        // ScrollableNavigationView), resolve the topmost visible ScrollableNavigationView.
        if (headerArea == null || !headerArea.isAttachedToWindow() || headerArea.getVisibility() != View.VISIBLE) {
            headerArea = findTopScrollableHeader(root, rootTop, rootH, density);
        }

        // Always keep top header transparent and elevated strictly above all scrolling content.
        int headerBot = rootTop;
        if (headerArea != null && headerArea.isAttachedToWindow() && headerArea.getVisibility() == View.VISIBLE) {
            clearNonGlassBackground(headerArea, state);
            clearNonGlassContainerTree(headerArea, state, 6);
            clearHeaderScrimViews(headerArea, state);
            liftFloatingView(headerArea, floatZ, state);
            int[] hdrLoc = new int[2];
            headerArea.getLocationInWindow(hdrLoc);
            if (headerArea.getHeight() > 0) {
                headerBot = Math.max(rootTop, hdrLoc[1] + headerArea.getHeight());
            }
        }

        // 1. Measure live gap between root and decor without blindly inflating root above QWERTY.
        int prevRootExtend = (state.sizedRootRef != null && state.sizedRootRef.get() == root)
                ? state.extendedRootBottomPx : 0;
        int liveGap = decorBot - currentRootBot;
        if (prevRootExtend == 0) {
            state.savedNavGapPx = (liveGap > 0 && liveGap <= maxRootExtend) ? liveGap : 0;
        }
        int navGapPx = (liveGap > 0 && liveGap <= maxRootExtend) ? liveGap : state.savedNavGapPx;
        int minPanelH = Math.round(180f * density);
        int baseHeight = state.qwertyRootHeight > minPanelH
                ? state.qwertyRootHeight
                : (state.origRootHeight > 0 ? state.origRootHeight : Math.max(0, rootH - prevRootExtend));
        int maxRootHeight = state.qwertySpanFromBottom > minPanelH
                ? Math.min(decor.getHeight(), Math.max(minPanelH, state.qwertySpanFromBottom - Math.max(0, liveGap)))
                : Math.min(decor.getHeight(), baseHeight);
        int desiredRootHeight = Math.min(maxRootHeight, baseHeight);

        boolean changed = false;
        boolean rootJustChanged = false;
        if (navGapPx > 0 || prevRootExtend > 0
                || (state.qwertySpanFromBottom > minPanelH && Math.abs(rootH - desiredRootHeight) > 2)) {
            rootJustChanged = applyRootBottomHeight(root, decor, state, navGapPx, liveGap, baseHeight, density);
            changed |= rootJustChanged;
        }

        if (state.extendedRootBottomPx > 0) {
            android.view.ViewParent p = root.getParent();
            for (int depth = 0; depth < 12 && p instanceof ViewGroup vg && p != decor; depth++) {
                unclipViewGroup(vg, state);
                p = vg.getParent();
            }
        }
        if (rootJustChanged) {
            return true;
        }
        int headerOnlyOverlap = clampInt(headerBot - rootTop, 0, maxTopHeaderH);
        View foundKitchenBar = null;

        int safeNavBot = decorBot - navGapPx;
        boolean hasFooterTabs = hasVisibleKind(state, KIND_EXPRESSION_TAB)
                || hasVisibleClassBySuffix(root, ".FixedHeightNavigationRow");
        int minPrimaryW = Math.round(rootW * 0.65f);
        int minPrimaryH = Math.round(rootH * 0.30f);
        Map<ViewGroup, Boolean> activePanels = new IdentityHashMap<>();
        Map<View, Boolean> adjustedMargins = new IdentityHashMap<>();
        Map<View, ScrollRowSaved> marginSaved = new IdentityHashMap<>();
        for (ScrollRowSaved existing : state.scrollRowStates.values()) {
            View existingMt = existing.marginTarget != null ? existing.marginTarget.get() : null;
            if (existingMt != null && !marginSaved.containsKey(existingMt)) {
                marginSaved.put(existingMt, existing);
            }
        }
        int[] svLoc = new int[2];
        int[] sibLoc = new int[2];
        int[] mtLoc = new int[2];

        for (int i = 0, n = state.scrollablePanels.size(); i < n; i++) {
            ViewGroup sv = state.scrollablePanels.get(i).get();
            if (sv == null || !sv.isAttachedToWindow() || sv.getVisibility() != View.VISIBLE) {
                continue;
            }
            ScrollRowSaved saved = state.scrollRowStates.get(sv);
            View marginTarget = saved != null && saved.marginTarget != null
                    ? saved.marginTarget.get()
                    : resolveMarginBleedTarget(sv, root);
            if (marginTarget == null || !(marginTarget.getLayoutParams() instanceof ViewGroup.MarginLayoutParams)) {
                state.scrollEdgeBlur.attachOrUpdate(sv, panelFillArgb, enableScrollBlur, density, 0f, 0f);
                continue;
            }

            ScrollRowSaved marginOwner = marginSaved.get(marginTarget);
            int prevTop = marginOwner != null ? marginOwner.appliedTop : (saved != null ? saved.appliedTop : 0);
            int prevBot = marginOwner != null ? marginOwner.appliedBottom : (saved != null ? saved.appliedBottom : 0);
            int unbledH = sv.getHeight() - prevTop - prevBot;
            boolean isPrimary = sv.getWidth() >= minPrimaryW && unbledH >= minPrimaryH;
            if (!isPrimary) {
                state.scrollEdgeBlur.attachOrUpdate(sv, panelFillArgb, enableScrollBlur, density, 0f, 0f);
                continue;
            }

            // Ensure headerArea's ancestor branch (e.g. KeyboardViewHolder 40) sits strictly above
            // sv's/marginTarget's branch (e.g. KeyboardViewHolder 43 holding Emoji Kitchen).
            if (headerArea != null && headerArea.isAttachedToWindow()) {
                liftBranchAbove(headerArea, marginTarget, root, floatZ, state);
            }

            // Detect Emoji Kitchen bar: collapsible AppBarLayout (res/zNi.xml, ~110dp tall with its
            // "Emoji Kitchen" title + stickers — taller than the 96dp header cap!) or static
            // sibling above EmojiPickerBodyRecyclerView (res/IH_.xml).
            int maxKitchenH = Math.max(Math.round(180f * density), Math.round(rootH * 0.45f));
            KitchenBarInfo kitchen = findEmojiKitchenBar(sv, root, maxKitchenH);
            if (kitchen != null && kitchen.view != null) {
                foundKitchenBar = kitchen.view;
                float kitchenZ = floatZ * 0.5f;
                clearNonGlassBackground(kitchen.view, state);
                clearNonGlassContainerTree(kitchen.view, state, 6);
                liftFloatingView(kitchen.view, kitchenZ, state);
                if (state.activeKitchenBarRef == null || state.activeKitchenBarRef.get() != kitchen.view) {
                    restoreKitchenClipBounds(state);
                    state.activeKitchenOrigAlpha = kitchen.view.getAlpha();
                    state.hasActiveKitchenOrigAlpha = true;
                    state.lastKitchenClipTop = -1;
                    state.lastKitchenClipW = -1;
                    state.lastKitchenClipH = -1;
                    state.lastKitchenAlpha = -1f;
                }
                state.activeKitchenBarRef = new WeakReference<>(kitchen.view);
                state.activeKitchenSvRef = new WeakReference<>(sv);
                state.activeKitchenIsAppBar = kitchen.isAppBarLayout;
                state.activeKitchenHeaderRef = headerArea != null ? new WeakReference<>(headerArea) : null;
                state.activeKitchenFallbackTop = headerBot;
                updateKitchenClipBounds(state);
            }

            sv.getLocationInWindow(svLoc);
            marginTarget.getLocationInWindow(mtLoc);
            int unbledTop = (marginTarget == sv ? svLoc[1] : mtLoc[1]) + prevTop;
            int unbledBot = (marginTarget == sv
                    ? (svLoc[1] + sv.getHeight())
                    : (mtLoc[1] + marginTarget.getHeight())) - prevBot;

            ViewGroup.MarginLayoutParams curMlp = (ViewGroup.MarginLayoutParams) marginTarget.getLayoutParams();
            int origLpHeight = marginOwner != null
                    ? marginOwner.origHeight
                    : (saved != null ? saved.origHeight : curMlp.height);
            boolean isWrapContent = origLpHeight == ViewGroup.LayoutParams.WRAP_CONTENT;
            boolean manageHeight = !isManagedByEmojiScrollingBehavior(marginTarget);
            boolean canScroll = false;
            try {
                canScroll = sv.canScrollVertically(1) || sv.canScrollVertically(-1);
            } catch (Throwable ignored) {
            }

            int rawTopOverlap = Math.max(0, unbledTop - rootTop);
            int topOverlap;
            if (kitchen != null && kitchen.view != null) {
                // AppBarLayout (res/zNi.xml): constant header-only overlap eliminates bouncing
                // while allowing emojis to bleed behind headerArea once Kitchen collapses.
                // Static sibling (res/IH_.xml): bleed behind Kitchen bar height (clipped at headerBot).
                if (kitchen.isAppBarLayout) {
                    topOverlap = headerOnlyOverlap;
                } else {
                    topOverlap = clampInt(kitchen.view.getHeight(), 0, maxKitchenH);
                }
            } else {
                boolean allowTopBleed = (!isWrapContent || canScroll)
                        && rawTopOverlap > 0
                        && rawTopOverlap <= maxTopHeaderH;
                topOverlap = allowTopBleed ? rawTopOverlap : 0;
            }

            View footerBar = findFooterBarNearBottom(marginTarget, root, unbledBot, density);
            boolean hasFooter = hasFooterTabs || footerBar != null;
            int footerOverlapPx = 0;
            if (footerBar != null) {
                clearNonGlassBackground(footerBar, state);
                clearNonGlassContainerTree(footerBar, state, 6);
                clearHeaderScrimViews(footerBar, state);
                clearElevationAndShadow(footerBar, state);
                liftFloatingView(footerBar, floatZ, state);
                liftBranchAbove(footerBar, marginTarget, root, floatZ, state);
                if (footerBar.getHeight() > 0
                        && footerBar.getTranslationY() < footerBar.getHeight() * 0.5f) {
                    footerBar.getLocationInWindow(sibLoc);
                    int footerTop = sibLoc[1];
                    if (unbledBot > footerTop + 4) {
                        footerOverlapPx = clampInt(unbledBot - footerTop, 0, maxBotOverlap);
                    }
                }
            }

            // On Emoji (res/zNi.xml), SoftKeyboardView/CoordinatorLayout can sit ~48dp above
            // the bottom v --- kb strip, leaving FixedHeightNavigationRow stranded above a
            // solid black gap. Pull tight footer containers down flush above the nav strip.
            if (hasFooter && footerBar != null) {
                int navStripTop = resolveNavStripTop(root, decorBot, navGapPx, density);
                changed |= extendFooterContainersToNavStrip(
                        footerBar, root, navStripTop, state, maxBotOverlap);
            }

            int targetBot = (state.extendedRootBottomPx <= 0 && decorBot - (rootTop + rootH) > maxRootExtend)
                    ? (rootTop + rootH)
                    : decorBot;
            int botMarginOverlap = (hasFooter || (isWrapContent && !canScroll))
                    ? 0
                    : clampInt(targetBot - unbledBot, 0, maxBotOverlap);
            int safeContentBot = Math.min(unbledBot, safeNavBot);
            int effectiveBot = Math.min(targetBot, unbledBot + botMarginOverlap);
            int botPadOverlap = hasFooter
                    ? footerOverlapPx
                    : clampInt(
                            Math.max(effectiveBot - safeContentBot,
                                    navGapPx > 0 ? Math.max(0, unbledBot - safeNavBot) : 0),
                            0, maxBotOverlap);

            activePanels.put(sv, Boolean.TRUE);
            if (saved == null) {
                int origTopM = marginOwner != null ? marginOwner.origTopMargin : curMlp.topMargin;
                int origBotM = marginOwner != null ? marginOwner.origBottomMargin : curMlp.bottomMargin;
                int origH = marginOwner != null ? marginOwner.origHeight : curMlp.height;
                saved = new ScrollRowSaved(
                        marginTarget,
                        origTopM, origBotM, origH,
                        sv.getPaddingLeft(), sv.getPaddingTop(), sv.getPaddingRight(), sv.getPaddingBottom(),
                        sv.getClipToPadding(), sv.getClipChildren());
                state.scrollRowStates.put(sv, saved);
            }
            if (!marginSaved.containsKey(marginTarget)) {
                marginSaved.put(marginTarget, saved);
            }

            int prevAppliedTop = saved.appliedTop;
            boolean needUpdate = (topOverlap != prevAppliedTop || botMarginOverlap != saved.appliedBottom);
            if (!adjustedMargins.containsKey(marginTarget)) {
                adjustedMargins.put(marginTarget, Boolean.TRUE);
                int desiredTopMargin = saved.origTopMargin - topOverlap;
                int desiredBotMargin = saved.origBottomMargin - botMarginOverlap;
                int desiredHeight = (manageHeight && saved.origHeight > 0)
                        ? saved.origHeight + topOverlap + botMarginOverlap
                        : curMlp.height;
                if (curMlp.topMargin != desiredTopMargin
                        || curMlp.bottomMargin != desiredBotMargin
                        || (manageHeight && saved.origHeight > 0 && curMlp.height != desiredHeight)) {
                    curMlp.topMargin = desiredTopMargin;
                    curMlp.bottomMargin = desiredBotMargin;
                    if (manageHeight && saved.origHeight > 0) {
                        curMlp.height = desiredHeight;
                    }
                    marginTarget.setLayoutParams(curMlp);
                    needUpdate = true;
                }
            }

            int desiredPadTop = saved.origPadTop + topOverlap;
            int desiredPadBot = saved.origPadBottom + botPadOverlap;
            if (sv.getPaddingTop() != desiredPadTop
                    || sv.getPaddingBottom() != desiredPadBot
                    || sv.getPaddingLeft() != saved.origPadLeft
                    || sv.getPaddingRight() != saved.origPadRight) {
                sv.setPadding(saved.origPadLeft, desiredPadTop, saved.origPadRight, desiredPadBot);
                needUpdate = true;
            }

            boolean wantClipToPadding = (topOverlap == 0 && botPadOverlap == 0) && saved.origClipToPadding;
            if (sv.getClipToPadding() != wantClipToPadding) {
                sv.setClipToPadding(wantClipToPadding);
            }
            if (!sv.getClipChildren()) {
                sv.setClipChildren(true);
            }
            // Clip sv strictly to its own [0,0,w,h] bounds so children can never escape past
            // sv.bottom onto FixedHeightNavigationRow when CoordinatorLayout is unclipped.
            if (sv.getWidth() > 0 && sv.getHeight() > 0 && (topOverlap > 0 || botPadOverlap > 0)) {
                int sw = sv.getWidth();
                int sh = sv.getHeight();
                if (saved.lastClipTop < 0 || saved.lastClipW != sw || saved.lastClipH != sh) {
                    int initTop = Math.max(0, Math.min(sh, saved.lastClipTop));
                    sv.setClipBounds(new Rect(0, initTop, sw, sh));
                    saved.lastClipTop = initTop;
                    saved.lastClipW = sw;
                    saved.lastClipH = sh;
                }
            }
            saved.appliedTop = topOverlap;
            saved.appliedBottom = botMarginOverlap;
            if (needUpdate) {
                changed = true;
            }

            // Fix GIFs/Stickers/Emoji starting scrolled up beneath the floating header labels when
            // paddingTop increases after RecyclerView already laid out item 0 at y = 0.
            if (topOverlap > 0 && (!saved.initialTopSynced || topOverlap > prevAppliedTop + 4)) {
                ensureScrollStartsBelowHeader(sv, desiredPadTop, saved, density);
            }

            clearNonGlassBackground(sv, state);

            // Unclip ancestors from sv up to root (handles CategoryViewPager wrapping sv!)
            // preserving bottom-padding clipping for footers, and keep header-zone sibling
            // backgrounds transparent WITHOUT lifting arbitrary siblings like Emoji Kitchen.
            View cur = sv;
            for (int depth = 0; depth < 18 && cur != null && cur != root; depth++) {
                android.view.ViewParent parentObj = cur.getParent();
                if (!(parentObj instanceof ViewGroup parent)) break;
                if (topOverlap > 0 || botMarginOverlap > 0) {
                    unclipViewGroup(parent, state);
                }
                if (parent != root) {
                    clearNonGlassContainerBackground(parent, state);
                }
                if (topOverlap > 0 || botMarginOverlap > 0) {
                    for (int j = 0, c = parent.getChildCount(); j < c; j++) {
                        View sib = parent.getChildAt(j);
                        if (sib == cur || sib.getVisibility() != View.VISIBLE
                                || sib.getWidth() <= 0 || sib.getHeight() <= 0
                                || sib.getHeight() > maxFloatH) {
                            continue;
                        }
                        if (kitchen != null && sib == kitchen.view) {
                            continue;
                        }
                        sib.getLocationInWindow(sibLoc);
                        int sibTop = sibLoc[1];
                        int sibBot = sibTop + sib.getHeight();
                        boolean inHeaderZone = topOverlap > 0 && sibBot <= unbledTop + 4;
                        boolean inFooterZone = botMarginOverlap > 0 && sibTop >= safeContentBot - 4;
                        if (inHeaderZone || inFooterZone) {
                            clearNonGlassContainerTree(sib, state, 2);
                            Object rawSibTag = sib.getTag();
                            if (sib == headerArea
                                    || (rawSibTag instanceof String st
                                    && (st.contains(".keyboard-header-area")
                                    || st.contains(".navbar.for-expression")))) {
                                clearHeaderScrimViews(sib, state);
                                liftFloatingView(sib, floatZ, state);
                            }
                        }
                    }
                }
                cur = parent;
            }

            float topBand = topOverlap > 0 ? topOverlap + bandPadPx : 0f;
            float botBand = botPadOverlap > 0 ? botPadOverlap + bandPadPx : 0f;
            state.scrollEdgeBlur.attachOrUpdate(
                    sv, panelFillArgb, enableScrollBlur, density, topBand, botBand);
        }

        if (foundKitchenBar == null) {
            restoreKitchenClipBounds(state);
        }

        // Restore any previously modified list views that are no longer active/visible.
        java.util.Iterator<Map.Entry<ViewGroup, ScrollRowSaved>> it =
                state.scrollRowStates.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<ViewGroup, ScrollRowSaved> entry = it.next();
            ViewGroup sv = entry.getKey();
            if (!activePanels.containsKey(sv)) {
                ScrollRowSaved s = entry.getValue();
                View mt = s.marginTarget != null ? s.marginTarget.get() : sv;
                boolean restoreMargins = mt == null || !adjustedMargins.containsKey(mt);
                restoreSingleScrollRow(sv, s, restoreMargins);
                state.scrollEdgeBlur.setTopClip(sv, 0, false);
                it.remove();
                changed = true;
            }
        }
        updateScrollClipBounds(state);
        return changed;
    }

    private static final class KitchenBarInfo {
        final View view;
        final boolean isAppBarLayout;

        KitchenBarInfo(View view, boolean isAppBarLayout) {
            this.view = view;
            this.isAppBarLayout = isAppBarLayout;
        }
    }

    /**
     * Finds an active Emoji Kitchen bar above {@code sv}:
     * - res/zNi.xml: visible AppBarLayout (or top horizontal RecyclerView bar) inside CoordinatorLayout.
     * - res/IH_.xml: visible non-empty ViewGroup sibling immediately above sv in a vertical LinearLayout.
     */
    private static KitchenBarInfo findEmojiKitchenBar(ViewGroup sv, View root, int maxH) {
        if (sv == null) return null;
        // Case 1: collapsible AppBarLayout inside CoordinatorLayout (res/zNi.xml).
        android.view.ViewParent p = sv.getParent();
        for (int depth = 0; depth < 12 && p instanceof ViewGroup vg && p != root; depth++) {
            if (vg.getClass().getName().endsWith(".CoordinatorLayout")) {
                for (int i = 0, c = vg.getChildCount(); i < c; i++) {
                    View ch = vg.getChildAt(i);
                    if (ch == null || ch == sv || ch.getVisibility() != View.VISIBLE
                            || ch.getHeight() <= 0 || ch.getHeight() > maxH
                            || !(ch instanceof ViewGroup chVg) || chVg.getChildCount() == 0) {
                        continue;
                    }
                    if (ch.getClass().getName().endsWith(".AppBarLayout")) {
                        return new KitchenBarInfo(ch, true);
                    }
                }
            }
            p = vg.getParent();
        }
        // Case 2: static ViewGroup sibling directly above EmojiPickerBodyRecyclerView (res/IH_.xml).
        if (sv.getParent() instanceof android.widget.LinearLayout ll
                && ll.getOrientation() == android.widget.LinearLayout.VERTICAL) {
            int svIdx = ll.indexOfChild(sv);
            for (int i = svIdx - 1; i >= 0; i--) {
                View sib = ll.getChildAt(i);
                if (sib != null && sib.getVisibility() == View.VISIBLE
                        && sib.getHeight() > 0 && sib.getHeight() <= maxH
                        && sib instanceof ViewGroup sibVg && sibVg.getChildCount() > 0) {
                    return new KitchenBarInfo(sib, false);
                }
            }
        }
        return null;
    }

    private static boolean isManagedByEmojiScrollingBehavior(View view) {
        if (view == null) return false;
        if (view.getClass().getName().endsWith(".EmojiPickerBodyRecyclerView")
                && view.getParent() != null
                && view.getParent().getClass().getName().endsWith(".CoordinatorLayout")) {
            return true;
        }
        return false;
    }

    /**
     * Clips AND fades the active Emoji Kitchen bar strictly below headerArea on every pre-draw
     * frame so a collapsing AppBarLayout can never paint over the floating top header icons on
     * any GPU/RenderNode implementation. Caches last clip/alpha to avoid redundant invalidations.
     */
    private static void updateKitchenClipBounds(SessionState state) {
        View kitchen = state.activeKitchenBarRef != null ? state.activeKitchenBarRef.get() : null;
        if (kitchen == null || !kitchen.isAttachedToWindow() || kitchen.getVisibility() != View.VISIBLE) {
            restoreKitchenClipBounds(state);
            return;
        }
        int w = kitchen.getWidth();
        int h = kitchen.getHeight();
        if (w <= 0 || h <= 0) return;

        int headerBot = state.activeKitchenFallbackTop;
        View header = state.activeKitchenHeaderRef != null ? state.activeKitchenHeaderRef.get() : null;
        int[] loc = state.tmpWinLoc;
        if (header != null && header.isAttachedToWindow()
                && header.getVisibility() == View.VISIBLE && header.getHeight() > 0) {
            header.getLocationInWindow(loc);
            headerBot = loc[1] + header.getHeight();
        }
        kitchen.getLocationInWindow(loc);
        int clipTop = Math.max(0, Math.min(h, headerBot - loc[1]));
        if (clipTop > 0) {
            if (state.lastKitchenClipTop != clipTop
                    || state.lastKitchenClipW != w
                    || state.lastKitchenClipH != h) {
                kitchen.setClipBounds(new Rect(0, clipTop, w, h));
                if (kitchen instanceof ViewGroup kvg) {
                    if (!kvg.getClipChildren()) kvg.setClipChildren(true);
                    if (!kvg.getClipToPadding()) kvg.setClipToPadding(true);
                }
                state.lastKitchenClipTop = clipTop;
                state.lastKitchenClipW = w;
                state.lastKitchenClipH = h;
            }
            float fade = clipTop >= h * 0.68f
                    ? 0f
                    : Math.max(0f, 1f - (clipTop / Math.max(1f, h * 0.50f)));
            float desiredAlpha = state.activeKitchenOrigAlpha * fade;
            if (Math.abs(state.lastKitchenAlpha - desiredAlpha) > 0.01f) {
                kitchen.setAlpha(desiredAlpha);
                state.lastKitchenAlpha = desiredAlpha;
            }
        } else {
            if (state.lastKitchenClipTop != 0) {
                if (kitchen.getClipBounds() != null) {
                    kitchen.setClipBounds(null);
                }
                state.lastKitchenClipTop = 0;
                state.lastKitchenClipW = w;
                state.lastKitchenClipH = h;
            }
            if (Math.abs(state.lastKitchenAlpha - state.activeKitchenOrigAlpha) > 0.01f) {
                kitchen.setAlpha(state.activeKitchenOrigAlpha);
                state.lastKitchenAlpha = state.activeKitchenOrigAlpha;
            }
        }
    }

    private static void restoreKitchenClipBounds(SessionState state) {
        View kitchen = state.activeKitchenBarRef != null ? state.activeKitchenBarRef.get() : null;
        if (kitchen != null) {
            try {
                if (kitchen.getClipBounds() != null) {
                    kitchen.setClipBounds(null);
                }
                if (state.hasActiveKitchenOrigAlpha) {
                    kitchen.setAlpha(state.activeKitchenOrigAlpha);
                }
            } catch (Throwable ignored) {
            }
        }
        state.activeKitchenBarRef = null;
        state.activeKitchenSvRef = null;
        state.activeKitchenIsAppBar = false;
        state.activeKitchenHeaderRef = null;
        state.activeKitchenFallbackTop = 0;
        state.hasActiveKitchenOrigAlpha = false;
        state.activeKitchenOrigAlpha = 1f;
        state.lastKitchenClipTop = -1;
        state.lastKitchenClipW = -1;
        state.lastKitchenClipH = -1;
        state.lastKitchenAlpha = -1f;
    }

    /**
     * Keeps each active scroll view's clipBounds synced to its live bounds on every pre-draw
     * frame so children cannot leak past sv.bottom onto FixedHeightNavigationRow while an ancestor
     * CoordinatorLayout is unclipped, and cannot bleed behind an expanded Emoji Kitchen AppBarLayout.
     * Zero allocations when dimensions haven't changed.
     */
    private static void updateScrollClipBounds(SessionState state) {
        if (state.scrollRowStates.isEmpty()) return;
        View kitchen = (state.activeKitchenIsAppBar && state.activeKitchenBarRef != null)
                ? state.activeKitchenBarRef.get() : null;
        View kitchenSv = (kitchen != null && state.activeKitchenSvRef != null)
                ? state.activeKitchenSvRef.get() : null;
        int kitchenBot = -1;
        boolean kitchenVisible = false;
        if (kitchen != null && kitchenSv != null
                && kitchen.isAttachedToWindow()
                && kitchen.getVisibility() == View.VISIBLE
                && kitchen.getHeight() > 0) {
            int[] loc = state.tmpWinLoc;
            int headerBot = state.activeKitchenFallbackTop;
            View header = state.activeKitchenHeaderRef != null ? state.activeKitchenHeaderRef.get() : null;
            if (header != null && header.isAttachedToWindow()
                    && header.getVisibility() == View.VISIBLE && header.getHeight() > 0) {
                header.getLocationInWindow(loc);
                headerBot = loc[1] + header.getHeight();
            }
            kitchen.getLocationInWindow(loc);
            kitchenBot = loc[1] + kitchen.getHeight();
            float density = kitchen.getResources().getDisplayMetrics().density;
            kitchenVisible = kitchenBot > headerBot + Math.round(2f * density);
        }
        for (Map.Entry<ViewGroup, ScrollRowSaved> e : state.scrollRowStates.entrySet()) {
            ViewGroup sv = e.getKey();
            ScrollRowSaved s = e.getValue();
            if (sv == null || s == null || !sv.isAttachedToWindow()) continue;
            if (s.appliedTop <= 0 && sv.getPaddingBottom() <= s.origPadBottom) continue;
            int w = sv.getWidth();
            int h = sv.getHeight();
            if (w <= 0 || h <= 0) continue;
            int clipTop = 0;
            boolean suppressTop = false;
            if (sv == kitchenSv && kitchenVisible) {
                int[] svLoc = state.tmpWinLoc;
                sv.getLocationInWindow(svLoc);
                clipTop = Math.max(0, Math.min(h, kitchenBot - svLoc[1]));
                suppressTop = true;
            }
            if (s.lastClipTop != clipTop || s.lastClipW != w || s.lastClipH != h) {
                sv.setClipBounds(new Rect(0, clipTop, w, h));
                s.lastClipTop = clipTop;
                s.lastClipW = w;
                s.lastClipH = h;
            }
            state.scrollEdgeBlur.setTopClip(sv, clipTop, suppressTop);
        }
    }

    /**
     * Resolves the top Y of the bottom dismiss/keyboard-switch strip (FrameLayout 0x7f0b05bf)
     * inside res/K9G.xml without relying on obfuscated resource IDs.
     */
    private static int resolveNavStripTop(View root, int decorBot, int navGapPx, float density) {
        int minStripH = Math.round(24f * density);
        int maxStripH = Math.round(68f * density);
        int[] loc = new int[2];
        if (root instanceof ViewGroup rg) {
            for (int i = 0, c = rg.getChildCount(); i < c; i++) {
                View ch = rg.getChildAt(i);
                if (ch instanceof android.widget.LinearLayout ll
                        && ll.getOrientation() == android.widget.LinearLayout.VERTICAL
                        && ll.getChildCount() >= 2) {
                    View last = ll.getChildAt(ll.getChildCount() - 1);
                    if (last != null && last.getVisibility() == View.VISIBLE
                            && last.getHeight() >= minStripH && last.getHeight() <= maxStripH) {
                        last.getLocationInWindow(loc);
                        return loc[1];
                    }
                }
            }
        }
        return decorBot - Math.max(0, navGapPx);
    }

    /**
     * Extends tight ancestor containers wrapping {@code footerBar} (e.g. CoordinatorLayout,
     * SoftKeyboardView, KeyboardViewHolder) down to {@code navStripTop} when Emoji leaves a
     * ~48dp empty black gap above the v --- kb strip. Capped per container to prevent layout loops.
     */
    private static boolean extendFooterContainersToNavStrip(
            View footerBar,
            View root,
            int navStripTop,
            SessionState state,
            int maxExtendPx) {
        boolean changed = false;
        int[] loc = state.tmpWinLoc;
        View cur = footerBar.getParent() instanceof View p ? p : null;
        for (int depth = 0; depth < 6 && cur != null && cur != root; depth++) {
            String cls = cur.getClass().getName();
            boolean isEligible = cls.endsWith(".CoordinatorLayout")
                    || cls.endsWith(".SoftKeyboardView")
                    || cls.endsWith(".KeyboardViewHolder")
                    || cls.endsWith(".KeyboardHolder");
            if (isEligible && cur.getHeight() > 0 && cur.getLayoutParams() != null) {
                Integer attemptsObj = state.extendedFooterAttempts.get(cur);
                int attempts = attemptsObj != null ? attemptsObj : 0;
                if (attempts >= 3) {
                    cur = cur.getParent() instanceof View np ? np : null;
                    continue;
                }
                cur.getLocationInWindow(loc);
                int curBot = loc[1] + cur.getHeight();
                int gap = navStripTop - curBot;
                if (gap > 16 && gap <= maxExtendPx) {
                    ViewGroup.LayoutParams lp = cur.getLayoutParams();
                    if (!state.extendedFooterContainers.containsKey(cur)) {
                        state.extendedFooterContainers.put(cur, lp.height);
                    }
                    int desiredH = cur.getHeight() + gap;
                    if (lp.height != desiredH) {
                        lp.height = desiredH;
                        cur.setLayoutParams(lp);
                        state.extendedFooterAttempts.put(cur, attempts + 1);
                        changed = true;
                    }
                }
            }
            cur = cur.getParent() instanceof View np ? np : null;
        }
        return changed;
    }

    private static void restoreFooterContainers(SessionState state) {
        if (!state.extendedFooterContainers.isEmpty()) {
            for (Map.Entry<View, Integer> e : state.extendedFooterContainers.entrySet()) {
                try {
                    View v = e.getKey();
                    int origH = e.getValue();
                    ViewGroup.LayoutParams lp = v.getLayoutParams();
                    if (lp != null && lp.height != origH) {
                        lp.height = origH;
                        v.setLayoutParams(lp);
                    }
                } catch (Throwable ignored) {
                }
            }
            state.extendedFooterContainers.clear();
        }
        state.extendedFooterAttempts.clear();
    }

    /**
     * 100% R8-safe initial scroll alignment: ensures a newly opened GIF/Sticker/Emoji list starts
     * cleanly below the floating header bar rather than leaving item 0 at y=0 after
     * {@code paddingTop} increases post-layout. Never calls obfuscated RecyclerView methods.
     */
    private static void ensureScrollStartsBelowHeader(
            ViewGroup sv, int desiredPadTop, ScrollRowSaved saved, float density) {
        if (sv == null || desiredPadTop <= 0 || sv.isPressed()) return;
        int maxAutoDelta = desiredPadTop + Math.round(24f * density);
        if (sv.getChildCount() > 0) {
            View first = sv.getChildAt(0);
            int delta = desiredPadTop - (first != null ? first.getTop() : desiredPadTop);
            if (delta > 2 && delta <= maxAutoDelta) {
                alignChildrenBelowPaddingTop(sv, desiredPadTop);
            } else if (delta <= 2) {
                saved.initialTopSynced = true;
                return;
            }
        }
        if (saved.topSyncRetries < 5) {
            saved.topSyncRetries++;
            final int targetPad = desiredPadTop;
            sv.post(() -> {
                try {
                    if (!sv.isAttachedToWindow() || sv.getVisibility() != View.VISIBLE
                            || sv.isPressed() || saved.initialTopSynced) {
                        return;
                    }
                    int livePad = Math.max(targetPad, sv.getPaddingTop());
                    if (sv.getChildCount() == 0) {
                        ensureScrollStartsBelowHeader(sv, livePad, saved, density);
                        return;
                    }
                    View first = sv.getChildAt(0);
                    int delta = livePad - (first != null ? first.getTop() : livePad);
                    if (delta > 2 && delta <= livePad + Math.round(24f * density)) {
                        alignChildrenBelowPaddingTop(sv, livePad);
                    }
                    saved.initialTopSynced = true;
                } catch (Throwable ignored) {
                }
            });
        } else {
            saved.initialTopSynced = true;
        }
    }

    private static void alignChildrenBelowPaddingTop(ViewGroup sv, int desiredPadTop) {
        if (sv.getChildCount() == 0) return;
        View first = sv.getChildAt(0);
        int delta = desiredPadTop - (first != null ? first.getTop() : desiredPadTop);
        if (delta <= 2) return;
        // 1. Public framework scrollBy (overridden by RecyclerView/ScrollView, never obfuscated).
        try {
            sv.scrollBy(0, -delta);
        } catch (Throwable ignored) {
        }
        // 2. Fallback: if RecyclerView clamped scrollBy at offset 0, shift visible children
        // directly using public View.offsetTopAndBottom so row 0 clears the floating header.
        if (sv.getChildCount() > 0) {
            View after = sv.getChildAt(0);
            int remaining = desiredPadTop - (after != null ? after.getTop() : desiredPadTop);
            if (remaining > 2) {
                for (int i = 0, c = sv.getChildCount(); i < c; i++) {
                    View ch = sv.getChildAt(i);
                    if (ch != null) {
                        ch.offsetTopAndBottom(remaining);
                    }
                }
                sv.invalidate();
            }
        }
    }

    /**
     * Resolves the view whose LayoutParams actually support margins. RecyclerViews placed directly
     * inside CategoryViewPager / ViewPager use ViewPager.LayoutParams (not MarginLayoutParams),
     * so we walk up to the CategoryViewPager itself for margin bleed while keeping padding & blur
     * directly on the scrolling RecyclerView.
     */
    private static View resolveMarginBleedTarget(ViewGroup sv, View root) {
        if (sv.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
            return sv;
        }
        android.view.ViewParent p = sv.getParent();
        for (int depth = 0; depth < 4 && p instanceof View vg && p != root; depth++) {
            String cls = vg.getClass().getName();
            if (cls.endsWith(".CategoryViewPager") || cls.endsWith("ViewPager")) {
                if (vg.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                    return vg;
                }
            }
            p = vg.getParent();
        }
        return null;
    }

    private static View findTopScrollableHeader(View root, int rootTop, int rootH, float density) {
        int maxH = Math.round(120f * density);
        int maxTopOffset = rootH / 3;
        int[] loc = new int[2];
        return findTopScrollableHeaderRec(root, rootTop, maxTopOffset, maxH, loc);
    }

    private static View findTopScrollableHeaderRec(
            View view, int rootTop, int maxTopOffset, int maxH, int[] loc) {
        if (view == null || view.getVisibility() != View.VISIBLE) return null;
        if (view.getClass().getName().endsWith(".ScrollableNavigationView")
                && view.getHeight() > 0 && view.getHeight() <= maxH) {
            view.getLocationInWindow(loc);
            if (loc[1] - rootTop <= maxTopOffset) {
                return view;
            }
        }
        if (view instanceof ViewGroup vg) {
            for (int i = 0, c = vg.getChildCount(); i < c; i++) {
                View hit = findTopScrollableHeaderRec(vg.getChildAt(i), rootTop, maxTopOffset, maxH, loc);
                if (hit != null) return hit;
            }
        }
        return null;
    }

    private static boolean hasVisibleClassBySuffix(View view, String suffix) {
        if (view == null || view.getVisibility() != View.VISIBLE) return false;
        if (view.getClass().getName().endsWith(suffix)) {
            return true;
        }
        if (view instanceof ViewGroup vg) {
            for (int i = 0, c = vg.getChildCount(); i < c; i++) {
                if (hasVisibleClassBySuffix(vg.getChildAt(i), suffix)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Lifts the direct child of the lowest common ancestor (LCA) of {@code floatingView} and
     * {@code contentView} on {@code floatingView}'s branch, so cross-container headers (such as
     * KeyboardViewHolder 40 vs KeyboardViewHolder 43 holding Emoji Kitchen) always sort strictly
     * above scrolling content in Android's RenderNode Z-ordering.
     */
    private static void liftBranchAbove(
            View floatingView,
            View contentView,
            View root,
            float targetZ,
            SessionState state) {
        if (floatingView == null || contentView == null || floatingView == contentView) return;
        Map<View, Boolean> contentAncestors = new IdentityHashMap<>();
        View cCur = contentView;
        for (int depth = 0; depth < 24 && cCur != null; depth++) {
            contentAncestors.put(cCur, Boolean.TRUE);
            if (cCur == root) break;
            android.view.ViewParent p = cCur.getParent();
            cCur = (p instanceof View pv) ? pv : null;
        }
        View fCur = floatingView;
        for (int depth = 0; depth < 24 && fCur != null && fCur != root; depth++) {
            android.view.ViewParent p = fCur.getParent();
            if (!(p instanceof View pv)) break;
            if (contentAncestors.containsKey(pv)) {
                liftFloatingView(fCur, targetZ, state);
                return;
            }
            fCur = pv;
        }
    }

    /**
     * Finds a bottom expression footer bar (e.g. FixedHeightNavigationRow holding
     * ABC | Emoji | GIF | Sticker | ;- | Backspace), including 0dp XML-height rows and
     * overlapping FrameLayout footers like res/5mh.xml.
     */
    private static View findFooterBarNearBottom(
            View target,
            View root,
            int unbledBot,
            float density) {
        int minH = Math.round(28f * density);
        int maxH = Math.round(88f * density);
        int botTol = Math.round(24f * density);
        int maxTopDist = Math.round(112f * density);
        int[] sibLoc = new int[2];
        View cur = target;
        for (int depth = 0; depth < 14 && cur != null && cur != root; depth++) {
            android.view.ViewParent parentObj = cur.getParent();
            if (!(parentObj instanceof ViewGroup parent)) break;
            for (int j = 0, c = parent.getChildCount(); j < c; j++) {
                View sib = parent.getChildAt(j);
                if (sib == cur || sib.getVisibility() != View.VISIBLE) {
                    continue;
                }
                if (sib.getClass().getName().endsWith(".FixedHeightNavigationRow")) {
                    return sib;
                }
                Object rawTag = sib.getTag();
                if (rawTag instanceof String tag && tag.contains(".navbar.for-expression-footer")) {
                    return sib;
                }
                if (sib.getHeight() < minH || sib.getHeight() > maxH) {
                    continue;
                }
                sib.getLocationInWindow(sibLoc);
                int sibTop = sibLoc[1];
                int sibBot = sibTop + sib.getHeight();
                if (sibBot >= unbledBot - botTol && sibTop >= unbledBot - maxTopDist
                        && countInteractiveDescendants(sib) >= 2) {
                    return sib;
                }
            }
            cur = parent;
        }
        return null;
    }

    private static int countInteractiveDescendants(View view) {
        if (view == null || view.getVisibility() != View.VISIBLE) return 0;
        if (isSoftKeyWrapper(view) || view.isClickable()) return 1;
        if (!(view instanceof ViewGroup vg)) return 0;
        int total = 0;
        for (int i = 0, c = vg.getChildCount(); i < c && total < 2; i++) {
            total += countInteractiveDescendants(vg.getChildAt(i));
        }
        return total;
    }

    private static boolean applyRootBottomHeight(
            View root,
            View decor,
            SessionState state,
            int navGapPx,
            int liveGap,
            int baseHeight,
            float density) {
        if (state.sizedRootRef != null && state.sizedRootRef.get() != root) {
            restoreRootBottomHeight(state);
        }
        boolean changed = false;
        ViewGroup.LayoutParams lp = root.getLayoutParams();
        if (lp == null) return false;
        if (state.sizedRootRef == null || state.sizedRootRef.get() != root) {
            state.sizedRootRef = new WeakReference<>(root);
            state.origRootHeight = lp.height;
        }
        int totalClearedPad = 0;
        int newlyClearedPad = 0;
        int remainingPad = Math.max(0, navGapPx);
        android.view.ViewParent p = root.getParent();
        for (int depth = 0; depth < 12 && p instanceof ViewGroup vg && p != decor && remainingPad > 0; depth++) {
            int curPadBot = vg.getPaddingBottom();
            if (curPadBot > 0 || state.clearedAncestorPadBottoms.containsKey(vg)) {
                if (!state.clearedAncestorPadBottoms.containsKey(vg)) {
                    state.clearedAncestorPadBottoms.put(vg, curPadBot);
                }
                int origPad = state.clearedAncestorPadBottoms.get(vg);
                int padClear = Math.min(origPad, remainingPad);
                int targetPadBot = origPad - padClear;
                if (curPadBot != targetPadBot) {
                    vg.setPadding(vg.getPaddingLeft(), vg.getPaddingTop(), vg.getPaddingRight(), targetPadBot);
                    newlyClearedPad += Math.max(0, curPadBot - targetPadBot);
                    changed = true;
                }
                totalClearedPad += padClear;
                remainingPad -= padClear;
            }
            p = vg.getParent();
        }
        int minPanelH = Math.round(180f * density);
        int effectiveGap = Math.max(0, Math.max(0, liveGap) - newlyClearedPad);
        int desiredRootHeight;
        if (state.qwertySpanFromBottom > minPanelH) {
            desiredRootHeight = Math.min(
                    decor.getHeight(),
                    Math.max(minPanelH, state.qwertySpanFromBottom - effectiveGap));
        } else {
            desiredRootHeight = Math.min(decor.getHeight(), baseHeight + totalClearedPad);
        }
        if (desiredRootHeight > 0 && lp.height != desiredRootHeight) {
            lp.height = desiredRootHeight;
            root.setLayoutParams(lp);
            changed = true;
        }
        if (state.extendedRootBottomPx != totalClearedPad) {
            state.extendedRootBottomPx = totalClearedPad;
            changed = true;
        }
        return changed;
    }

    private static boolean restoreRootBottomHeight(SessionState state) {
        boolean changed = false;
        if (!state.clearedAncestorPadBottoms.isEmpty()) {
            for (Map.Entry<ViewGroup, Integer> e : state.clearedAncestorPadBottoms.entrySet()) {
                try {
                    ViewGroup vg = e.getKey();
                    int origPad = e.getValue();
                    if (vg.getPaddingBottom() != origPad) {
                        vg.setPadding(vg.getPaddingLeft(), vg.getPaddingTop(), vg.getPaddingRight(), origPad);
                        changed = true;
                    }
                } catch (Throwable ignored) {
                }
            }
            state.clearedAncestorPadBottoms.clear();
        }
        View root = state.sizedRootRef != null ? state.sizedRootRef.get() : null;
        if (root != null) {
            try {
                ViewGroup.LayoutParams lp = root.getLayoutParams();
                if (lp != null && lp.height != state.origRootHeight) {
                    lp.height = state.origRootHeight;
                    root.setLayoutParams(lp);
                    changed = true;
                }
            } catch (Throwable ignored) {
            }
        }
        state.sizedRootRef = null;
        state.origRootHeight = 0;
        state.extendedRootBottomPx = 0;
        return changed;
    }

    private static boolean restoreFloatingScrollRows(SessionState state) {
        boolean changed = false;
        restoreKitchenClipBounds(state);
        restoreFooterContainers(state);
        if (!state.scrollRowStates.isEmpty()) {
            for (Map.Entry<ViewGroup, ScrollRowSaved> e : state.scrollRowStates.entrySet()) {
                restoreSingleScrollRow(e.getKey(), e.getValue(), true);
                state.scrollEdgeBlur.setTopClip(e.getKey(), 0, false);
                changed = true;
            }
            state.scrollRowStates.clear();
        }
        if (!state.unclippedAncestors.isEmpty()) {
            for (Map.Entry<ViewGroup, ClipSaved> e : state.unclippedAncestors.entrySet()) {
                try {
                    ViewGroup vg = e.getKey();
                    ClipSaved cs = e.getValue();
                    vg.setClipChildren(cs.origClipChildren);
                    vg.setClipToPadding(cs.origClipToPadding);
                } catch (Throwable ignored) {
                }
            }
            state.unclippedAncestors.clear();
        }
        if (!state.liftedFloatingViews.isEmpty()) {
            for (Map.Entry<View, Float> e : state.liftedFloatingViews.entrySet()) {
                try {
                    e.getKey().setTranslationZ(e.getValue());
                } catch (Throwable ignored) {
                }
            }
            state.liftedFloatingViews.clear();
        }
        changed |= restoreRootBottomHeight(state);
        return changed;
    }

    private static void restoreSingleScrollRow(
            ViewGroup sv, ScrollRowSaved s, boolean restoreMargins) {
        if (sv == null || s == null) return;
        try {
            if (restoreMargins) {
                View mt = s.marginTarget != null ? s.marginTarget.get() : sv;
                if (mt != null && mt.getLayoutParams() instanceof ViewGroup.MarginLayoutParams mlp) {
                    if (mlp.topMargin != s.origTopMargin
                            || mlp.bottomMargin != s.origBottomMargin
                            || (s.origHeight > 0 && mlp.height != s.origHeight)) {
                        mlp.topMargin = s.origTopMargin;
                        mlp.bottomMargin = s.origBottomMargin;
                        if (s.origHeight > 0) {
                            mlp.height = s.origHeight;
                        }
                        mt.setLayoutParams(mlp);
                    }
                }
            }
            sv.setPadding(s.origPadLeft, s.origPadTop, s.origPadRight, s.origPadBottom);
            sv.setClipToPadding(s.origClipToPadding);
            sv.setClipChildren(s.origClipChildren);
            if (sv.getClipBounds() != null) {
                sv.setClipBounds(null);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void unclipViewGroup(ViewGroup vg, SessionState state) {
        if (vg == null) return;
        if (!state.unclippedAncestors.containsKey(vg)) {
            state.unclippedAncestors.put(vg, new ClipSaved(vg.getClipChildren(), vg.getClipToPadding()));
        }
        if (vg.getClipChildren()) vg.setClipChildren(false);
        // Preserve clipToPadding when an ancestor uses paddingBottom (e.g. res/5mh.xml's 52dp)
        // to keep scrolling lists above the expression footer bar.
        if (vg.getClipToPadding() && vg.getPaddingBottom() == 0) {
            vg.setClipToPadding(false);
        }
    }

    private static void liftFloatingView(View v, float targetZ, SessionState state) {
        if (v == null) return;
        if (!state.liftedFloatingViews.containsKey(v)) {
            state.liftedFloatingViews.put(v, v.getTranslationZ());
        }
        if (v.getTranslationZ() < targetZ) {
            v.setTranslationZ(targetZ);
        }
    }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static void clearHeaderScrimViews(View headerRoot, SessionState state) {
        if (!(headerRoot instanceof ViewGroup vg)) return;
        int minW = Math.round(headerRoot.getWidth() * 0.7f);
        int minH = Math.round(headerRoot.getHeight() * 0.6f);
        if (minW <= 0 || minH <= 0) return;
        clearHeaderScrimRecursive(vg, minW, minH, state, 3);
    }

    private static void clearHeaderScrimRecursive(
            ViewGroup vg, int minW, int minH, SessionState state, int maxDepth) {
        for (int i = 0, c = vg.getChildCount(); i < c; i++) {
            View ch = vg.getChildAt(i);
            if (ch == null || ch.getVisibility() != View.VISIBLE) continue;
            if (ch instanceof ViewGroup sub) {
                clearNonGlassContainerBackground(sub, state);
                if (maxDepth > 0) {
                    clearHeaderScrimRecursive(sub, minW, minH, state, maxDepth - 1);
                }
            } else if (ch instanceof ImageView
                    && ch.getTag() instanceof String t
                    && t.contains(".for-expression-navigation.arrow")) {
                clearNonGlassBackground(ch, state);
            } else if (!(ch instanceof ImageView) && !(ch instanceof TextView)
                    && !ch.isClickable()
                    && ch.getWidth() >= minW && ch.getHeight() >= minH) {
                clearNonGlassBackground(ch, state);
            }
        }
    }

    private static void clearNonGlassContainerTree(View v, SessionState state, int maxDepth) {
        if (v == null || maxDepth < 0 || !(v instanceof ViewGroup vg)) return;
        clearNonGlassContainerBackground(vg, state);
        if (maxDepth == 0) return;
        for (int i = 0, c = vg.getChildCount(); i < c; i++) {
            View child = vg.getChildAt(i);
            if (child != null && child.getVisibility() == View.VISIBLE && child instanceof ViewGroup) {
                clearNonGlassContainerTree(child, state, maxDepth - 1);
            }
        }
    }

    private static void clearNonGlassBackground(View v, SessionState state) {
        Drawable bg = v.getBackground();
        if (bg == null || bg instanceof CouiGlassKeyDrawable || bg instanceof CouiActionKeyDrawable) return;
        if (bg instanceof ColorDrawable cd && cd.getColor() == Color.TRANSPARENT) return;
        if (!state.originalSurfaceBackgrounds.containsKey(v)) {
            state.originalSurfaceBackgrounds.put(v, bg);
        }
        v.setBackgroundColor(Color.TRANSPARENT);
    }

    private static void clearNonGlassContainerBackground(View v, SessionState state) {
        if (!(v instanceof ViewGroup)) return;
        if (v.isClickable() || isSoftKeyWrapper(v)) return;
        Object rawTag = v.getTag();
        if (rawTag instanceof String tag) {
            if (hasToken(tag, ".expression-search-box")
                    || hasToken(tag, ".expression-search-container")
                    || hasToken(tag, ".bg-chip-item-suggestion")
                    || hasToken(tag, ".keyboard-clipboard-item")) {
                return;
            }
        }
        clearNonGlassBackground(v, state);
    }

    private static boolean applyRootTopBreathingRoom(View root, float density, SessionState state) {
        if (!state.originalPaddings.containsKey(root)) {
            state.originalPaddings.put(root, new Rect(
                    root.getPaddingLeft(), root.getPaddingTop(),
                    root.getPaddingRight(), root.getPaddingBottom()));
        }
        Rect orig = state.originalPaddings.get(root);
        if (orig == null) return false;
        int padTop = Math.max(orig.top, Math.round(7f * density));
        if (root.getPaddingTop() != padTop) {
            root.setPadding(orig.left, padTop, orig.right, orig.bottom);
            return true;
        }
        return false;
    }

    private static boolean applyHeaderPadding(View header, int sidePaddingDp, float density, SessionState state) {
        if (!state.originalPaddings.containsKey(header)) {
            state.originalPaddings.put(header, new Rect(
                    header.getPaddingLeft(), header.getPaddingTop(),
                    header.getPaddingRight(), header.getPaddingBottom()));
        }
        Rect orig = state.originalPaddings.get(header);
        if (orig == null) return false;
        int padTop = Math.max(orig.top, Math.round(3f * density));
        int padBot = Math.max(orig.bottom, Math.round(5f * density));
        int desiredSide = Math.round(Math.max(7f, sidePaddingDp + 3f) * density);
        int padH = Math.max(orig.left, desiredSide);
        int padR = Math.max(orig.right, desiredSide);
        boolean changed = false;
        if (header.getPaddingTop() != padTop || header.getPaddingBottom() != padBot
                || header.getPaddingLeft() != padH || header.getPaddingRight() != padR) {
            header.setPadding(padH, padTop, padR, padBot);
            changed = true;
        }
        if (header instanceof ViewGroup vg) {
            vg.setClipToPadding(false);
            vg.setClipChildren(false);
        }
        return changed;
    }

    /**
     * Applies user-configurable left/right side margins to .keyboard-body-area cleanly
     * without altering vertical key row spacing.
     */
    private static boolean applyBodySidePadding(SessionState state, int sidePaddingDp, float density) {
        int extraSidePx = Math.round(Math.max(0, sidePaddingDp) * density);
        boolean changed = false;
        for (int i = 0, n = state.bodyAreas.size(); i < n; i++) {
            View body = state.bodyAreas.get(i).get();
            if (body == null || !body.isAttachedToWindow()) continue;
            if (!state.originalPaddings.containsKey(body)) {
                state.originalPaddings.put(body, new Rect(
                        body.getPaddingLeft(), body.getPaddingTop(),
                        body.getPaddingRight(), body.getPaddingBottom()));
            }
            Rect orig = state.originalPaddings.get(body);
            if (orig == null) continue;
            int padL = orig.left + extraSidePx;
            int padR = orig.right + extraSidePx;
            if (body.getPaddingLeft() != padL || body.getPaddingRight() != padR || body.getPaddingTop() != orig.top) {
                body.setPadding(padL, orig.top, padR, orig.bottom);
                changed = true;
            }
        }
        return changed;
    }

    private static void configureAccessPointsBarAlignment(
            ViewGroup bar,
            boolean rightAlign,
            float density,
            SessionState state) {
        bar.setClipChildren(false);
        bar.setClipToPadding(false);

        if (!rightAlign) {
            removeBarLayoutListener(state);
            bar.requestLayout();
            return;
        }

        if (state.observedBar != bar || state.barLayoutListener == null) {
            removeBarLayoutListener(state);
            View.OnLayoutChangeListener listener = (v, l, t, r, b, ol, ot, or, ob) -> {
                if (v instanceof ViewGroup vg) {
                    applyRightAlignedToolbarLayout(vg, density);
                }
            };
            bar.addOnLayoutChangeListener(listener);
            state.observedBar = bar;
            state.barLayoutListener = listener;
        }
        applyRightAlignedToolbarLayout(bar, density);
    }

    private static void applyRightAlignedToolbarLayout(ViewGroup bar, float density) {
        int barW = bar.getWidth();
        int barH = bar.getHeight();
        if (barW <= 0 || barH <= 0) return;

        List<View> items = new ArrayList<>(6);
        for (int i = 0, c = bar.getChildCount(); i < c; i++) {
            View child = bar.getChildAt(i);
            if (child.getVisibility() != View.VISIBLE || child.getWidth() <= 0) continue;
            // Do not interfere while user is dragging an item or when an expanded text label is shown
            if (Math.abs(child.getTranslationX()) > 1f || Math.abs(child.getTranslationY()) > 1f) {
                return;
            }
            if (hasVisibleExpandLabel(child)) {
                return;
            }
            String cls = child.getClass().getName();
            if (cls.endsWith("SoftKeyView") || child.isClickable()) {
                items.add(child);
            }
        }
        int count = items.size();
        if (count == 0) return;

        // Sort by existing left edge so user's custom drag order is always preserved
        Collections.sort(items, (a, b) -> Integer.compare(a.getLeft(), b.getLeft()));

        // Even ~7dp gaps between right-side 43.5dp circles.
        int slotW = Math.round(50.5f * density);
        int availW = barW - bar.getPaddingLeft() - bar.getPaddingRight();
        if (count * slotW > availW) {
            slotW = Math.max(Math.round(44.5f * density), availW / count);
        }
        int rightEdge = barW - bar.getPaddingRight() - Math.round(4.0f * density);
        int startX = Math.max(bar.getPaddingLeft(), rightEdge - count * slotW);

        for (int i = 0; i < count; i++) {
            View child = items.get(i);
            int targetL = startX + i * slotW;
            int targetR = targetL + slotW;
            int targetT = child.getTop();
            int targetB = child.getBottom();
            int childH = Math.max(1, targetB - targetT);
            if (child.getLeft() != targetL || child.getRight() != targetR) {
                child.measure(
                        View.MeasureSpec.makeMeasureSpec(slotW, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(childH, View.MeasureSpec.EXACTLY));
                child.layout(targetL, targetT, targetR, targetB);
            }
        }
    }

    private static boolean hasVisibleExpandLabel(View view) {
        Object tag = view.getTag();
        if (tag instanceof String s && s.contains(".label.access-point-item") && view.getVisibility() == View.VISIBLE) {
            if (view instanceof TextView tv && tv.getText() != null && tv.getText().length() > 0) {
                return true;
            }
        }
        if (view instanceof ViewGroup vg) {
            for (int i = 0, c = vg.getChildCount(); i < c; i++) {
                if (hasVisibleExpandLabel(vg.getChildAt(i))) return true;
            }
        }
        return false;
    }

    private static void removeBarLayoutListener(SessionState state) {
        if (state.observedBar != null && state.barLayoutListener != null) {
            try {
                state.observedBar.removeOnLayoutChangeListener(state.barLayoutListener);
            } catch (Throwable ignored) {
            }
        }
        state.observedBar = null;
        state.barLayoutListener = null;
    }

    private static boolean isAlreadyClaimedPillChain(View candidate, Map<View, Boolean> claimed) {
        if (claimed.containsKey(candidate)) return true;
        // Check ancestors up to 4 levels
        android.view.ViewParent p = candidate.getParent();
        for (int i = 0; i < 4 && p instanceof View pv; i++) {
            if (claimed.containsKey(pv)) return true;
            p = pv.getParent();
        }
        // Check if any already-claimed pill is a descendant of candidate
        for (View existing : claimed.keySet()) {
            if (isDescendantOf(existing, candidate)) return true;
        }
        return false;
    }

    private static void clearAllBackgroundAndForeground(View v, SessionState state) {
        Drawable bg = v.getBackground();
        if (bg != null && !(bg instanceof ColorDrawable cd && cd.getColor() == Color.TRANSPARENT)) {
            if (bg instanceof CouiGlassKeyDrawable glass) {
                if (!state.replacedBackgrounds.containsKey(v)) {
                    state.replacedBackgrounds.put(v, glass.getOriginal());
                }
            } else if (!state.replacedBackgrounds.containsKey(v)) {
                state.replacedBackgrounds.put(v, bg);
            }
            v.setBackgroundColor(Color.TRANSPARENT);
        }
        clearRedundantForeground(v, state);
    }

    /**
     * Clears nested Gboard ripple/circle backgrounds and foregrounds inside toolbar buttons
     * so only a single circular glass pill is rendered per button.
     */
    private static void clearToolbarNestedDrawables(View pillTarget, String sourceTag, SessionState state) {
        clearRedundantForeground(pillTarget, state);

        // If this is the Mic button (.background-icon.for-mic), clear sibling .item-ripple foreground
        if (sourceTag.startsWith(".background-icon.for-mic") && pillTarget.getParent() instanceof ViewGroup parent) {
            clearAllBackgroundAndForeground(parent, state);
            for (int i = 0, c = parent.getChildCount(); i < c; i++) {
                View sib = parent.getChildAt(i);
                if (sib == pillTarget) continue;
                Object st = sib.getTag();
                if (st instanceof String s && s.contains(".item-ripple")) {
                    clearAllBackgroundAndForeground(sib, state);
                }
            }
        }

        // Clear nested child backgrounds/foregrounds inside the pill slot.
        if (pillTarget instanceof ViewGroup vg) {
            clearChildContainerDrawables(vg, state);
        }

        // Also clear any duplicate background on an immediate non-bar parent wrapper inside AccessPointsBar
        if (pillTarget.getParent() instanceof View parent) {
            String pCls = parent.getClass().getName();
            if (pCls.endsWith(".AccessPointsBarItemSoftKeyView")) {
                clearAllBackgroundAndForeground(parent, state);
            }
        }
    }

    private static void clearChildContainerDrawables(ViewGroup group, SessionState state) {
        for (int i = 0, c = group.getChildCount(); i < c; i++) {
            View child = group.getChildAt(i);
            Object rawTag = child.getTag();
            String tag = rawTag instanceof String s ? s : "";
            if (tag.contains(".for-voice-animation") || tag.contains(".for-voice-ring")) {
                continue;
            }
            clearAllBackgroundAndForeground(child, state);
            if (child instanceof ViewGroup sub) {
                clearChildContainerDrawables(sub, state);
            }
        }
    }

    private static void clearRedundantBackground(View v, SessionState state) {
        Drawable bg = v.getBackground();
        if (bg == null) return;
        if (bg instanceof CouiGlassKeyDrawable || bg instanceof CouiActionKeyDrawable) return;
        if (bg instanceof ColorDrawable cd && cd.getColor() == Color.TRANSPARENT) return;
        if (!state.replacedBackgrounds.containsKey(v)) {
            state.replacedBackgrounds.put(v, bg);
        }
        v.setBackgroundColor(Color.TRANSPARENT);
    }

    private static void clearRedundantForeground(View v, SessionState state) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        Drawable fg = v.getForeground();
        if (fg == null) return;
        if (!state.replacedForegrounds.containsKey(v)) {
            state.replacedForegrounds.put(v, fg);
        }
        v.setForeground(null);
    }

    /**
     * Suppresses native RenderNode elevation shadows on translucent glass keycaps (e.g. from
     * Gboard bordered theme elevation rules) so HWUI shadow frames and inscribed-rect cutouts
     * do not bleed through beneath CouiGlassKeyDrawable.
     */
    private static void clearElevationAndShadow(View v, SessionState state) {
        float elevation = v.getElevation();
        if (elevation != 0f) {
            if (!state.originalElevations.containsKey(v)) {
                state.originalElevations.put(v, elevation);
            }
            v.setElevation(0f);
        }
        float translationZ = v.getTranslationZ();
        if (translationZ != 0f) {
            if (!state.originalTranslationZs.containsKey(v)) {
                state.originalTranslationZs.put(v, translationZ);
            }
            v.setTranslationZ(0f);
        }
        StateListAnimator animator = v.getStateListAnimator();
        if (animator != null) {
            if (!state.originalStateListAnimators.containsKey(v)) {
                state.originalStateListAnimators.put(v, animator);
            }
            v.setStateListAnimator(null);
        }
    }

    private static void makeInnerSurfaceTransparent(View v, SessionState state) {
        Drawable bg = v.getBackground();
        if (bg == null) return;
        if (bg instanceof ColorDrawable cd && cd.getColor() == Color.TRANSPARENT) return;
        if (!state.originalSurfaceBackgrounds.containsKey(v)) {
            state.originalSurfaceBackgrounds.put(v, bg);
        }
        v.setBackgroundColor(Color.TRANSPARENT);
    }

    private static void applyGlassKey(
            View view,
            int role,
            int fillArgb,
            int activatedFillArgb,
            float radiusPx,
            float lineAlpha,
            float innerGlowAlpha,
            boolean showSpacebarWaveform,
            ColorOs17Palette palette,
            int keyGapDp,
            float density,
            SessionState state) {
        Drawable current = view.getBackground();
        if (view.getVisibility() != View.VISIBLE || view.getWidth() <= 0 || view.getHeight() <= 0) {
            return;
        }
        boolean isPrimaryKey = (role == CouiGlassKeyDrawable.ROLE_LETTER
                || role == CouiGlassKeyDrawable.ROLE_MODIFIER
                || role == CouiGlassKeyDrawable.ROLE_SPACE
                || role == CouiGlassKeyDrawable.ROLE_CIRCLE_PILL);
        if (current == null && !isPrimaryKey) {
            return;
        }

        CouiGlassKeyDrawable glass;
        if (current instanceof CouiGlassKeyDrawable existing) {
            glass = existing;
            if (glass.getAppliedKeyGapDp() != keyGapDp
                    && (role == CouiGlassKeyDrawable.ROLE_LETTER
                    || role == CouiGlassKeyDrawable.ROLE_MODIFIER
                    || role == CouiGlassKeyDrawable.ROLE_SPACE)) {
                Rect visualInset = extractVisualInset(glass.getOriginal(), role, density);
                normalizeKeyVisualInset(visualInset, view, role, keyGapDp, density);
                glass.setVisualInset(visualInset);
                glass.setAppliedKeyGapDp(keyGapDp);
            }
        } else {
            Rect visualInset = extractVisualInset(current, role, density);
            if (role == CouiGlassKeyDrawable.ROLE_LETTER
                    || role == CouiGlassKeyDrawable.ROLE_MODIFIER
                    || role == CouiGlassKeyDrawable.ROLE_SPACE) {
                // Uniform horizontal key spacing across letters, spacebar, and modifiers.
                normalizeKeyVisualInset(visualInset, view, role, keyGapDp, density);
            } else if (role == CouiGlassKeyDrawable.ROLE_CHIP && visualInset.isEmpty()) {
                int p = Math.round(3.5f * density);
                visualInset.set(p, p, p, p);
            }
            Rect pad = new Rect();
            boolean hasPad = current != null && current.getPadding(pad);
            glass = new CouiGlassKeyDrawable(current, role, density, visualInset, pad, hasPad);
            glass.setAppliedKeyGapDp(keyGapDp);
            state.replacedBackgrounds.put(view, current);
            view.setBackground(glass);
        }

        // Guard against stuck-pressed state after switching keyboard panels (e.g. Emoji -> QWERTY)
        if (!view.isPressed()) {
            if (view.getScaleX() != 1f || view.getScaleY() != 1f) {
                view.setScaleX(1f);
                view.setScaleY(1f);
            }
            glass.clearDynamicEffects();
        }

        // Clear Gboard's Material backgroundTintList so it does not paint an opaque veil over glass.
        clearBackgroundTint(view, state);

        // Remove Gboard's rectangular foreground ripple overlay and native elevation shadow so
        // spotlight, neighbor glow, and translucent glass fills render cleanly.
        if (role == CouiGlassKeyDrawable.ROLE_LETTER
                || role == CouiGlassKeyDrawable.ROLE_MODIFIER
                || role == CouiGlassKeyDrawable.ROLE_SPACE) {
            clearRedundantForeground(view, state);
            clearElevationAndShadow(view, state);
        }

        glass.updateStyle(
                fillArgb,
                activatedFillArgb,
                radiusPx,
                lineAlpha,
                innerGlowAlpha,
                palette.dark,
                palette.keyShadowColor,
                showSpacebarWaveform,
                palette.configVersion);
    }

    /**
     * Preserves Gboard's native vertical insets at default spacing (keeping Enter aligned with the
     * bottom row, spacebar full-height, and labels vertically centered) while scaling horizontal
     * and vertical keycap gaps cleanly according to {@code keyGapDp}.
     */
    private static void normalizeKeyVisualInset(Rect inset, View view, int role, int keyGapDp, float density) {
        int deltaPx = Math.round((keyGapDp - ColorOs17Prefs.DEFAULT_KEY_GAP_DP) * 0.5f * density);
        int minH = Math.round(-2.5f * density);
        int minV = Math.round(1.5f * density);
        int maxVAdd = Math.round(6f * density);

        if (role == CouiGlassKeyDrawable.ROLE_SPACE) {
            // Gboard's .space_bar already has ~3dp horizontal margin inside its SoftKeyView slot;
            // apply only the delta relative to default so spacebar matches neighbor key gaps.
            inset.left = Math.max(minH, deltaPx);
            inset.right = Math.max(minH, deltaPx);
            if (deltaPx != 0) {
                int minTop = inset.top > 0 ? minV : 0;
                int minBot = inset.bottom > 0 ? minV : 0;
                inset.top = Math.max(minTop, Math.min(inset.top + maxVAdd, inset.top + deltaPx));
                inset.bottom = Math.max(minBot, Math.min(inset.bottom + maxVAdd, inset.bottom + deltaPx));
            }
            return;
        }
        int uniformH = Math.round(keyGapDp * 0.5f * density);
        inset.left = uniformH;
        inset.right = uniformH;
        // Preserve Gboard's extracted vertical insets; only supply a safe fallback if empty
        if (inset.top == 0 && inset.bottom == 0) {
            int fallbackV = Math.round(4.8f * density);
            inset.top = fallbackV;
            inset.bottom = fallbackV;
        }
        if (deltaPx != 0) {
            inset.top = Math.max(minV, Math.min(inset.top + maxVAdd, inset.top + deltaPx));
            inset.bottom = Math.max(minV, Math.min(inset.bottom + maxVAdd, inset.bottom + deltaPx));
        }

        if (role == CouiGlassKeyDrawable.ROLE_MODIFIER && view != null) {
            Object rawTag = view.getTag();
            String tag = rawTag instanceof String s ? s : "";
            String desc = resolveKeyContentDescription(view);
            int extraGap = Math.round(keyGapDp * density); // 2x total gap between Shift<->Z & M<->Backspace
            if (tag.contains(".for-capslock-key") || tag.contains(".for-shift-key")
                    || desc.contains("shift") || desc.contains("caps")) {
                inset.right += extraGap;
            } else if (desc.contains("delete") || desc.contains("backspace")) {
                inset.left += extraGap;
            }
        }
    }

    private static void adjustInsetForKeyGap(Rect inset, int keyGapDp, float density) {
        int deltaPx = Math.round((keyGapDp - ColorOs17Prefs.DEFAULT_KEY_GAP_DP) * 0.5f * density);
        if (deltaPx == 0) return;
        int minH = Math.round(-2.5f * density);
        int minV = Math.round(1.5f * density);
        int maxVAdd = Math.round(6f * density);
        inset.left = Math.max(minH, inset.left + deltaPx);
        inset.right = Math.max(minH, inset.right + deltaPx);
        int minTop = inset.top > 0 ? minV : 0;
        int minBot = inset.bottom > 0 ? minV : 0;
        inset.top = Math.max(minTop, Math.min(inset.top + maxVAdd, inset.top + deltaPx));
        inset.bottom = Math.max(minBot, Math.min(inset.bottom + maxVAdd, inset.bottom + deltaPx));
    }

    private static void clearBackgroundTint(View view, SessionState state) {
        ColorStateList tint = view.getBackgroundTintList();
        if (tint != null) {
            if (!state.originalBackgroundTints.containsKey(view)) {
                state.originalBackgroundTints.put(view, tint);
            }
            view.setBackgroundTintList(null);
        }
    }

    private static void applyActionKey(
            View view,
            float radiusPx,
            float keyLineAlpha,
            float keyGlowAlpha,
            float actionLineAlpha,
            ColorOs17Prefs.Config cfg,
            ColorOs17Palette palette,
            Typeface keyTypeface,
            float density,
            SessionState state) {
        boolean matchNormalKeys = cfg.enterAccentMode == ColorOs17Prefs.ACCENT_MATCH_KEYS;
        clearRedundantForeground(view, state);
        clearBackgroundTint(view, state);

        if (matchNormalKeys) {
            // Render Enter/Search in normal key glass while preserving its native inset bounds.
            if (view instanceof ImageView img && img.getDrawable() != null) {
                Drawable currentImg = img.getDrawable();
                CouiGlassKeyDrawable glass;
                if (currentImg instanceof CouiGlassKeyDrawable existing) {
                    glass = existing;
                    if (glass.getAppliedKeyGapDp() != cfg.keyGapDp) {
                        Rect visualInset = extractVisualInset(glass.getOriginal(), CouiGlassKeyDrawable.ROLE_LETTER, density);
                        adjustInsetForKeyGap(visualInset, cfg.keyGapDp, density);
                        glass.setVisualInset(visualInset);
                        glass.setAppliedKeyGapDp(cfg.keyGapDp);
                    }
                } else {
                    Drawable orig = (currentImg instanceof CouiActionKeyDrawable act)
                            ? act.getOriginal() : currentImg;
                    Rect visualInset = extractVisualInset(orig, CouiGlassKeyDrawable.ROLE_LETTER, density);
                    adjustInsetForKeyGap(visualInset, cfg.keyGapDp, density);
                    Rect pad = new Rect();
                    boolean hasPad = orig != null && orig.getPadding(pad);
                    glass = new CouiGlassKeyDrawable(
                            orig, CouiGlassKeyDrawable.ROLE_LETTER, density, visualInset, pad, hasPad);
                    glass.setAppliedKeyGapDp(cfg.keyGapDp);
                    if (!state.replacedImageDrawables.containsKey(img)) {
                        state.replacedImageDrawables.put(img, orig);
                    }
                    img.setImageDrawable(glass);
                    img.setScaleType(ImageView.ScaleType.FIT_XY);
                }
                glass.updateStyle(
                        palette.letterKeyFill,
                        palette.modifierActivatedFill,
                        radiusPx,
                        keyLineAlpha,
                        keyGlowAlpha,
                        palette.dark,
                        palette.keyShadowColor,
                        false,
                        palette.configVersion);
            } else {
                Drawable currentBg = view.getBackground();
                if (currentBg == null) return;
                CouiGlassKeyDrawable glass;
                if (currentBg instanceof CouiGlassKeyDrawable existing) {
                    glass = existing;
                    if (glass.getAppliedKeyGapDp() != cfg.keyGapDp) {
                        Rect visualInset = extractVisualInset(glass.getOriginal(), CouiGlassKeyDrawable.ROLE_LETTER, density);
                        adjustInsetForKeyGap(visualInset, cfg.keyGapDp, density);
                        glass.setVisualInset(visualInset);
                        glass.setAppliedKeyGapDp(cfg.keyGapDp);
                    }
                } else {
                    Drawable orig = (currentBg instanceof CouiActionKeyDrawable act)
                            ? act.getOriginal() : currentBg;
                    Rect visualInset = extractVisualInset(orig, CouiGlassKeyDrawable.ROLE_LETTER, density);
                    adjustInsetForKeyGap(visualInset, cfg.keyGapDp, density);
                    Rect pad = new Rect();
                    boolean hasPad = orig != null && orig.getPadding(pad);
                    glass = new CouiGlassKeyDrawable(
                            orig, CouiGlassKeyDrawable.ROLE_LETTER, density, visualInset, pad, hasPad);
                    glass.setAppliedKeyGapDp(cfg.keyGapDp);
                    if (!state.replacedBackgrounds.containsKey(view)) {
                        state.replacedBackgrounds.put(view, orig);
                    }
                    view.setBackground(glass);
                }
                glass.updateStyle(
                        palette.letterKeyFill,
                        palette.modifierActivatedFill,
                        radiusPx,
                        keyLineAlpha,
                        keyGlowAlpha,
                        palette.dark,
                        palette.keyShadowColor,
                        false,
                        palette.configVersion);
            }
        } else if (view instanceof ImageView img && img.getDrawable() != null) {
            Drawable currentImg = img.getDrawable();
            CouiActionKeyDrawable action;
            if (currentImg instanceof CouiActionKeyDrawable existing) {
                action = existing;
                if (action.getAppliedKeyGapDp() != cfg.keyGapDp) {
                    Rect visualInset = extractVisualInset(action.getOriginal(), CouiGlassKeyDrawable.ROLE_LETTER, density);
                    adjustInsetForKeyGap(visualInset, cfg.keyGapDp, density);
                    action.setVisualInset(visualInset);
                    action.setAppliedKeyGapDp(cfg.keyGapDp);
                }
            } else {
                Drawable orig = (currentImg instanceof CouiGlassKeyDrawable gl)
                        ? gl.getOriginal() : currentImg;
                Rect visualInset = extractVisualInset(orig, CouiGlassKeyDrawable.ROLE_LETTER, density);
                adjustInsetForKeyGap(visualInset, cfg.keyGapDp, density);
                Rect pad = new Rect();
                boolean hasPad = orig != null && orig.getPadding(pad);
                action = new CouiActionKeyDrawable(orig, density, visualInset, pad, hasPad);
                action.setAppliedKeyGapDp(cfg.keyGapDp);
                if (!state.replacedImageDrawables.containsKey(img)) {
                    state.replacedImageDrawables.put(img, orig);
                }
                img.setImageDrawable(action);
                img.setScaleType(ImageView.ScaleType.FIT_XY);
            }
            action.updateStyle(
                    palette.enterAccent,
                    radiusPx,
                    actionLineAlpha,
                    palette.dark,
                    palette.configVersion);
            if (view.getBackground() != null && !(view.getBackground() instanceof ColorDrawable)) {
                state.replacedBackgrounds.putIfAbsent(view, view.getBackground());
                view.setBackground(null);
            }
        } else {
            Drawable currentBg = view.getBackground();
            if (currentBg == null) return;
            CouiActionKeyDrawable action;
            if (currentBg instanceof CouiActionKeyDrawable existing) {
                action = existing;
                if (action.getAppliedKeyGapDp() != cfg.keyGapDp) {
                    Rect visualInset = extractVisualInset(action.getOriginal(), CouiGlassKeyDrawable.ROLE_LETTER, density);
                    adjustInsetForKeyGap(visualInset, cfg.keyGapDp, density);
                    action.setVisualInset(visualInset);
                    action.setAppliedKeyGapDp(cfg.keyGapDp);
                }
            } else {
                Drawable orig = (currentBg instanceof CouiGlassKeyDrawable gl)
                        ? gl.getOriginal() : currentBg;
                Rect visualInset = extractVisualInset(orig, CouiGlassKeyDrawable.ROLE_LETTER, density);
                adjustInsetForKeyGap(visualInset, cfg.keyGapDp, density);
                Rect pad = new Rect();
                boolean hasPad = orig != null && orig.getPadding(pad);
                action = new CouiActionKeyDrawable(orig, density, visualInset, pad, hasPad);
                action.setAppliedKeyGapDp(cfg.keyGapDp);
                if (!state.replacedBackgrounds.containsKey(view)) {
                    state.replacedBackgrounds.put(view, orig);
                }
                view.setBackground(action);
            }
            action.updateStyle(
                    palette.enterAccent,
                    radiusPx,
                    actionLineAlpha,
                    palette.dark,
                    palette.configVersion);
        }

        // Also style foreground icon/label inside the Enter SoftKeyView
        if (view instanceof ViewGroup vg) {
            for (int i = 0, c = vg.getChildCount(); i < c; i++) {
                tintActionForeground(vg.getChildAt(i), palette.enterForeground,
                        cfg.oppoIconsEnabled, keyTypeface, density, state);
            }
        }
        if (view.getParent() instanceof ViewGroup parent) {
            for (int i = 0, c = parent.getChildCount(); i < c; i++) {
                View sibling = parent.getChildAt(i);
                if (sibling != view) {
                    tintActionForeground(sibling, palette.enterForeground,
                            cfg.oppoIconsEnabled, keyTypeface, density, state);
                }
            }
        }
    }

    private static void tintActionForeground(
            View view,
            int fgColor,
            boolean oppoIconsEnabled,
            Typeface typeface,
            float density,
            SessionState state) {
        if (view instanceof TextView tv) {
            tv.setTextColor(fgColor);
            applyKeyTypeface(tv, typeface, state);
        } else if (view instanceof ImageView img) {
            Object tag = view.getTag();
            if (tag instanceof String s && s.contains(".background-icon")) return;
            Drawable d = img.getDrawable();
            if (d instanceof CouiActionKeyDrawable || d instanceof CouiGlassKeyDrawable) return;
            if (oppoIconsEnabled && tryApplyActionIcon(img, fgColor, density, state)) {
                return;
            }
            img.setImageTintList(ColorStateList.valueOf(fgColor));
            img.setColorFilter(fgColor, PorterDuff.Mode.SRC_IN);
        } else if (view instanceof ViewGroup group) {
            for (int i = 0, c = group.getChildCount(); i < c; i++) {
                tintActionForeground(group.getChildAt(i), fgColor, oppoIconsEnabled,
                        typeface, density, state);
            }
        }
    }

    private static boolean tryApplyActionIcon(
            ImageView img,
            int fgColor,
            float density,
            SessionState state) {
        String desc = resolveKeyContentDescription(img);
        int iconType = 0;
        float sizeDp = 23f;
        if (desc.contains("search")) {
            iconType = CouiVectorIcons.ICON_SEARCH;
            sizeDp = 23f;
        } else if (desc.contains("done")) {
            iconType = CouiVectorIcons.ICON_DONE;
            sizeDp = 23.5f;
        } else if (desc.contains("next") || desc.equals("go")) {
            iconType = CouiVectorIcons.ICON_NEXT;
            sizeDp = 23f;
        } else if (desc.contains("enter") || desc.contains("return")
                || desc.contains("newline") || desc.contains("new line") || desc.contains("line")) {
            iconType = CouiVectorIcons.ICON_RETURN;
            sizeDp = 23.5f;
        }
        if (iconType == 0) return false;

        state.actionIconCanary = new WeakReference<>(img);
        Drawable cur = img.getDrawable();
        if (cur instanceof CouiVectorIcons.CouiIconDrawable existing && existing.getIconType() == iconType) {
            existing.setIconColor(fgColor);
            img.clearColorFilter();
            img.setImageTintList(null);
            return true;
        }
        if (!state.replacedIconDrawables.containsKey(img)) {
            state.replacedIconDrawables.put(img, cur);
        }
        if (!state.originalImageTints.containsKey(img)) {
            state.originalImageTints.put(img, img.getImageTintList());
        }
        img.clearColorFilter();
        img.setImageTintList(null);
        img.setImageDrawable(CouiVectorIcons.create(iconType, density, fgColor, sizeDp));
        return true;
    }

    private static View resolveCirclePillTarget(View iconOrPill, String tag, float density) {
        // Canonicalize pinned toolbar items onto AccessPointsBarItemSoftKeyView so nested
        // shapes cannot stack inside the same button.
        View scan = iconOrPill;
        for (int depth = 0; depth < 4 && scan != null; depth++) {
            if (scan.getClass().getName().endsWith(".AccessPointsBarItemSoftKeyView")) {
                return scan;
            }
            if (scan.getParent() instanceof View pv) {
                scan = pv;
            } else {
                break;
            }
        }
        if (tag.startsWith(".background-icon.for-mic") || tag.startsWith(".background-icon.for-sticky-mic")) {
            // Promote mic pill to its outer FrameLayout slot so it matches the 43.5dp toolbar circles.
            if (iconOrPill.getParent() instanceof View parent) {
                int pw = parent.getWidth();
                int ph = parent.getHeight();
                int maxSlot = Math.round(64f * density);
                if (pw > 0 && ph > 0 && pw <= maxSlot && ph <= maxSlot
                        && Math.min(pw, ph) > Math.min(iconOrPill.getWidth(), iconOrPill.getHeight())) {
                    return parent;
                }
            }
            return iconOrPill;
        }
        if (!tag.startsWith(".icon.for-access-point-icon")
                && !tag.startsWith(".icon.for-category-key")) {
            return iconOrPill;
        }
        int minSlot = Math.round(34f * density);
        int maxSlotW = Math.round(80f * density);
        int maxSlotH = Math.round(64f * density);
        View best = iconOrPill;
        View cur = iconOrPill;
        for (int depth = 0; depth < 3; depth++) {
            if (!(cur.getParent() instanceof View parent)) break;
            Object pTag = parent.getTag();
            if (pTag instanceof String s && isInnerSurfaceTag(s)) break;
            int pw = parent.getWidth();
            int ph = parent.getHeight();
            if (pw > maxSlotW || ph > maxSlotH) break;
            if (parent instanceof ViewGroup vg && countVisibleChildren(vg) > 2) break;
            if (Math.min(pw, ph) >= minSlot) {
                best = parent;
                if (Math.min(pw, ph) >= Math.round(38f * density)) {
                    break;
                }
            }
            cur = parent;
        }
        return best;
    }

    private static int countVisibleChildren(ViewGroup group) {
        int visible = 0;
        for (int i = 0, c = group.getChildCount(); i < c; i++) {
            if (group.getChildAt(i).getVisibility() == View.VISIBLE) visible++;
        }
        return visible;
    }

    private static void tintSelectableTabContent(View root, int activeColor, int inactiveColor, SessionState state) {
        ColorStateList csl = new ColorStateList(
                new int[][]{
                        new int[]{android.R.attr.state_selected},
                        new int[]{android.R.attr.state_activated},
                        new int[]{}
                },
                new int[]{activeColor, activeColor, inactiveColor}
        );
        applySelectableTintRecursive(root, csl, state);
    }

    private static void applySelectableTintRecursive(View v, ColorStateList csl, SessionState state) {
        if (v instanceof ImageView iv) {
            Object rawTag = iv.getTag();
            String tag = rawTag instanceof String s ? s : "";
            if (isPhotoContent(iv, tag, null)) {
                clearIconTint(iv, state);
                return;
            }
            if (!state.originalImageTints.containsKey(iv)) {
                state.originalImageTints.put(iv, iv.getImageTintList());
            }
            iv.setImageTintList(csl);
        } else if (v instanceof TextView tv) {
            if (!state.originalTextColors.containsKey(tv)) {
                state.originalTextColors.put(tv, tv.getTextColors());
            }
            tv.setTextColor(csl);
        }
        if (v instanceof ViewGroup vg) {
            for (int i = 0, c = vg.getChildCount(); i < c; i++) {
                applySelectableTintRecursive(vg.getChildAt(i), csl, state);
            }
        }
    }

    private static void styleKeyContent(
            View keyBgView,
            boolean isSpaceBar,
            boolean lettersUppercase,
            ColorOs17Prefs.Config cfg,
            Typeface keyTypeface,
            int primaryColor,
            int secondaryColor,
            float density,
            SessionState state) {
        View scope = keyBgView;
        if (!isSoftKeyWrapper(scope)) {
            View cur = scope;
            for (int depth = 0; depth < 2; depth++) {
                if (cur.getParent() instanceof View parent) {
                    if (isSoftKeyWrapper(parent)) {
                        scope = parent;
                        break;
                    }
                    cur = parent;
                } else {
                    break;
                }
            }
        }
        styleKeyScopeRecursive(scope, keyBgView, isSpaceBar, lettersUppercase, cfg,
                keyTypeface, primaryColor, secondaryColor, density, state);
    }

    private static void styleKeyScopeRecursive(
            View view,
            View keyBgView,
            boolean isSpaceBar,
            boolean lettersUppercase,
            ColorOs17Prefs.Config cfg,
            Typeface keyTypeface,
            int primaryColor,
            int secondaryColor,
            float density,
            SessionState state) {
        if (view == null || view.getVisibility() != View.VISIBLE) return;
        Object rawTag = view.getTag();
        String tag = rawTag instanceof String s ? s : "";
        if (tag.contains(".for-action-key")) return;

        if (view instanceof TextView tv) {
            boolean isSubLabel = tag.contains(".label.secondary") || tag.contains("sub_label");
            if (isSubLabel) {
                float targetAlpha = cfg.hideSubLabels ? 0f : 1f;
                if (Math.abs(tv.getAlpha() - targetAlpha) > 0.01f) {
                    tv.setAlpha(targetAlpha);
                }
                state.subLabelViews.put(tv, Boolean.TRUE);
            } else if (isSpaceBar && cfg.spacebarWaveformEnabled && tag.contains(".label.for-space-key")) {
                // Hide Gboard's "English" language text when user enables the ColorOS spacebar waveform
                if (tv.getAlpha() > 0.01f) {
                    tv.setAlpha(0f);
                }
                state.subLabelViews.put(tv, Boolean.TRUE);
            } else if (isSpaceBar && !cfg.spacebarWaveformEnabled && tag.contains(".label.for-space-key")) {
                if (tv.getAlpha() < 0.99f) {
                    tv.setAlpha(1f);
                }
            }

            if (keyTypeface != null) {
                applyKeyTypeface(tv, keyTypeface, state);
            }
            if (!isSubLabel) {
                applyKeyFontScale(tv, cfg.keyFontScalePct, state);
            }
            int color = isSubLabel ? secondaryColor : primaryColor;
            if (!state.originalTextColors.containsKey(tv)) {
                state.originalTextColors.put(tv, tv.getTextColors());
            }
            tv.setTextColor(color);
            if (tag.contains(".label.for-prime-page-switch")) {
                state.switchKeyCanary = new WeakReference<>(tv);
            }
            if (tag.contains(".label.for-function-key")
                    || (state.tintCanary == null && !isSubLabel && tv.getText() != null && tv.getText().length() > 0)) {
                state.tintCanary = new WeakReference<>(tv);
            }
        } else if (view instanceof ImageView img) {
            if (isBackgroundOrBorderImageView(img, view == keyBgView, tag, isSpaceBar)) {
                return;
            }
            if (!isKnownMonochromeIconTag(tag) && isPhotoContent(img, tag, keyBgView)) {
                clearIconTint(img, state);
                return;
            }
            // Swap native ColorOS 17 outline icons (Toolbox, Mic, Shift/Caps, Backspace, Emoji, Writing Tools)
            if ((cfg.oppoIconsEnabled || cfg.writingToolsGradientEnabled)
                    && tryApplyOppoIcon(img, tag, primaryColor, cfg.oppoIconsEnabled,
                    cfg.writingToolsGradientEnabled, lettersUppercase, cfg.keyGapDp, density, state)) {
                return;
            }
            if (!state.originalImageTints.containsKey(img)) {
                state.originalImageTints.put(img, img.getImageTintList());
            }
            img.setImageTintList(ColorStateList.valueOf(primaryColor));
            img.setColorFilter(primaryColor, PorterDuff.Mode.SRC_IN);
            if (tag.contains(".icon.for-function-key")) {
                state.iconTintCanary = new WeakReference<>(img);
            }
        } else if (view instanceof ViewGroup group) {
            for (int i = 0, c = group.getChildCount(); i < c; i++) {
                styleKeyScopeRecursive(group.getChildAt(i), keyBgView, isSpaceBar,
                        lettersUppercase, cfg, keyTypeface, primaryColor, secondaryColor, density, state);
            }
        }
    }

    /**
     * True when the view shows a picture or multi-color sticker thumbnail rather than a monochrome
     * icon. Tinting replaces every opaque pixel with one color, turning photos/stickers white.
     */
    private static boolean isPhotoContent(ImageView img, String tag, View card) {
        // Gboard tags every icon in a clipboard card; only the copied picture or GIF has no tag.
        if (tag.isEmpty() && card != null && card.getTag() instanceof String cardTag
                && hasToken(cardTag, ".keyboard-clipboard-item")) {
            return true;
        }
        Drawable d = img.getDrawable();
        for (int depth = 0; depth < 4 && d != null; depth++) {
            if (d instanceof CouiVectorIcons.CouiIconDrawable) {
                return false;
            }
            if (d instanceof StateListDrawable sld) {
                Drawable cur = sld.getCurrent();
                if (cur == d) break;
                d = cur;
            } else if (d instanceof DrawableWrapper wrapper) {
                Drawable inner = wrapper.getDrawable();
                if (inner == d) break;
                d = inner;
            } else {
                break;
            }
        }
        if (d == null) return false;
        if (d instanceof BitmapDrawable bd) {
            return isMultiColorBitmap(bd.getBitmap());
        }
        String cls = d.getClass().getName();
        if (cls.contains("Gif") || cls.contains("Webp") || cls.contains("AnimatedImage")
                || cls.contains("RoundedBitmap") || cls.contains("Sticker")) {
            return true;
        }
        return d instanceof android.graphics.drawable.Animatable
                && !cls.contains("AnimatedVector")
                && !cls.contains("Ripple")
                && !cls.contains("StateList");
    }

    private static boolean isMultiColorBitmap(android.graphics.Bitmap bmp) {
        if (bmp == null || bmp.isRecycled()) return false;
        if (!bmp.hasAlpha()) return true;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && bmp.getConfig() == android.graphics.Bitmap.Config.HARDWARE) {
            return true;
        }
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        if (w <= 0 || h <= 0) return false;
        int stepX = Math.max(1, w / 8);
        int stepY = Math.max(1, h / 8);
        boolean hasRef = false;
        int r0 = 0;
        int g0 = 0;
        int b0 = 0;
        try {
            for (int y = stepY / 2; y < h; y += stepY) {
                for (int x = stepX / 2; x < w; x += stepX) {
                    int px = bmp.getPixel(x, y);
                    int a = Color.alpha(px);
                    if (a < 48) continue;
                    int r = Color.red(px);
                    int g = Color.green(px);
                    int b = Color.blue(px);
                    int maxC = Math.max(r, Math.max(g, b));
                    int minC = Math.min(r, Math.min(g, b));
                    if (maxC - minC > 36) {
                        return true;
                    }
                    if (!hasRef) {
                        r0 = r;
                        g0 = g;
                        b0 = b;
                        hasRef = true;
                    } else if (Math.abs(r - r0) + Math.abs(g - g0) + Math.abs(b - b0) > 80) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
            return true;
        }
        return false;
    }

    /** Undoes an icon tint left on a reused view that now shows a picture. */
    private static void clearIconTint(ImageView img, SessionState state) {
        if (!state.originalImageTints.containsKey(img)) return;
        img.clearColorFilter();
        img.setImageTintList(state.originalImageTints.remove(img));
    }

    private static void applyKeyTypeface(TextView tv, Typeface tf, SessionState state) {
        if (tf == null) return;
        if (!state.originalTypefaces.containsKey(tv)) {
            state.originalTypefaces.put(tv, tv.getTypeface());
        }
        if (tv.getTypeface() != tf) {
            tv.setTypeface(tf);
        }
    }

    private static void applyKeyFontScale(TextView tv, int scalePct, SessionState state) {
        if (scalePct == ColorOs17Prefs.DEFAULT_FONT_SCALE_PCT && !state.originalTextSizes.containsKey(tv)) {
            return;
        }
        if (!state.originalTextSizes.containsKey(tv)) {
            state.originalTextSizes.put(tv, tv.getTextSize());
        }
        Float origPx = state.originalTextSizes.get(tv);
        if (origPx == null || origPx <= 1f) return;
        float targetPx = origPx * (scalePct / 100f);
        if (Math.abs(tv.getTextSize() - targetPx) > 0.35f) {
            tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, targetPx);
        }
    }

    private static void applyOppoIconsInScope(
            View view,
            int iconColor,
            boolean oppoIconsEnabled,
            boolean writingToolsGradient,
            boolean lettersUppercase,
            int keyGapDp,
            float density,
            SessionState state) {
        if (view == null || view.getVisibility() != View.VISIBLE) return;
        if (view instanceof ImageView img) {
            Object rawTag = view.getTag();
            String tag = rawTag instanceof String s ? s : "";
            tryApplyOppoIcon(img, tag, iconColor, oppoIconsEnabled, writingToolsGradient,
                    lettersUppercase, keyGapDp, density, state);
        } else if (view instanceof ViewGroup vg) {
            for (int i = 0, c = vg.getChildCount(); i < c; i++) {
                applyOppoIconsInScope(vg.getChildAt(i), iconColor, oppoIconsEnabled,
                        writingToolsGradient, lettersUppercase, keyGapDp, density, state);
            }
        }
    }

    private static boolean detectLettersUppercase(SessionState state) {
        for (int i = 0, n = state.targets.size(); i < n; i++) {
            TaggedTarget t = state.targets.get(i);
            if (t.kind != KIND_LETTER_KEY) continue;
            View v = t.view.get();
            if (v == null || !v.isAttachedToWindow()) continue;
            TextView tv = findFirstPrimaryLetterTextView(v);
            if (tv != null) {
                state.letterCaseCanary = new WeakReference<>(tv);
                return isTextViewUppercase(tv);
            }
        }
        return false;
    }

    private static TextView findFirstPrimaryLetterTextView(View view) {
        if (view == null || view.getVisibility() != View.VISIBLE) return null;
        if (view instanceof TextView tv) {
            Object rawTag = tv.getTag();
            String tag = rawTag instanceof String s ? s : "";
            if (!tag.contains(".label.secondary") && !tag.contains("sub_label")) {
                CharSequence cs = tv.getText();
                if (cs != null && cs.length() == 1 && Character.isLetter(cs.charAt(0))) {
                    return tv;
                }
            }
            return null;
        }
        if (view instanceof ViewGroup vg) {
            for (int i = 0, c = vg.getChildCount(); i < c; i++) {
                TextView found = findFirstPrimaryLetterTextView(vg.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private static boolean isTextViewUppercase(TextView tv) {
        CharSequence cs = tv.getText();
        if (cs == null || cs.length() == 0) return false;
        return Character.isUpperCase(cs.charAt(0));
    }

    private static boolean isWritingToolsIcon(ImageView img) {
        Object rawTag = img.getTag();
        String tag = rawTag instanceof String s ? s.toLowerCase(Locale.US) : "";
        if (tag.contains("background-icon") || tag.contains("chevron") || tag.contains("arrow")) {
            return false;
        }
        String desc = resolveKeyContentDescription(img);
        if (desc.contains("writing") || desc.contains("proofread") || desc.contains("rewrite")
                || tag.contains("jarvis") || tag.contains("writing_tools") || tag.contains("writing-tools")) {
            return true;
        }
        if (img.getParent() instanceof ViewGroup parent) {
            for (int i = 0, c = parent.getChildCount(); i < c; i++) {
                View sib = parent.getChildAt(i);
                if (sib instanceof TextView tv && tv.getText() != null) {
                    String txt = tv.getText().toString().toLowerCase(Locale.US);
                    if (txt.contains("writing") || txt.contains("proofread")) {
                        if (img.getLeft() <= parent.getWidth() / 2) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    private static boolean isKnownMonochromeIconTag(String tag) {
        if (tag == null || tag.isEmpty()) return false;
        return tag.contains(".icon.for-access-point-icon.entry")
                || tag.contains(".icon.for-header-icon.for-mic")
                || tag.contains(".for-capslock-key")
                || tag.contains(".for-shift-key")
                || tag.contains(".icon.for-function-key")
                || tag.contains(".expression-search-entry-icon")
                || tag.contains(".expression-search-result-icon")
                || tag.contains(".expression-query-candidate-icon")
                || tag.contains(".expression-query-autofill-icon");
    }

    private static boolean isToolboxEntryIcon(ImageView img, String tag) {
        if (tag.contains(".icon.for-access-point-icon.entry")) {
            return true;
        }
        if (tag.contains(".icon.for-access-point-icon") && img.getParent() instanceof View parent) {
            Object pt = parent.getTag();
            if (pt instanceof String ps && ps.contains(".access-point-entry-menu-icon")) {
                return true;
            }
            if (parent.getParent() instanceof View gp) {
                Object gpt = gp.getTag();
                if (gpt instanceof String gps && gps.contains(".access-point-entry-menu-icon")) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Replaces Gboard's stock Material Toolbox, Mic, Emoji, 3-state Shift/CapsLock, Backspace,
     * and optional Gradient Writing Tools icons with pixel-calibrated ColorOS 17 vector drawables.
     */
    private static boolean tryApplyOppoIcon(
            ImageView img,
            String tag,
            int iconColor,
            boolean oppoIconsEnabled,
            boolean writingToolsGradient,
            boolean lettersUppercase,
            int keyGapDp,
            float density,
            SessionState state) {
        int iconType = 0;
        float sizeDp = 21f;

        if (writingToolsGradient && isWritingToolsIcon(img)) {
            iconType = CouiVectorIcons.ICON_WRITING_TOOLS_GRADIENT;
            sizeDp = 23f;
        } else if (!oppoIconsEnabled) {
            return false;
        } else if (isToolboxEntryIcon(img, tag)) {
            // Top-left toolbox briefcase icon
            iconType = CouiVectorIcons.ICON_TOOLBOX;
            sizeDp = 22.5f;
            state.entryIconCanary = new WeakReference<>(img);
        } else if (tag.contains(".icon.for-header-icon.for-mic")) {
            String desc = resolveKeyContentDescription(img);
            int[] loc = new int[2];
            img.getLocationOnScreen(loc);
            int screenW = img.getResources().getDisplayMetrics().widthPixels;
            boolean isLeftSide = loc[0] > 0 && screenW > 0 && loc[0] < (screenW / 2);
            if (isLeftSide || desc.contains("close") || desc.contains("cancel") || desc.contains("dismiss")) {
                iconType = CouiVectorIcons.ICON_CLOSE;
                sizeDp = 21f;
            } else if (isActiveVoiceMicButton(img, tag, desc)) {
                Drawable orig = state.replacedImageDrawables.remove(img);
                if (orig != null) {
                    img.setImageDrawable(orig);
                }
                return false;
            } else {
                iconType = CouiVectorIcons.ICON_MIC;
                sizeDp = 22.5f;
                state.micIconCanary = new WeakReference<>(img);
            }
        } else if (tag.contains(".for-capslock-key") || tag.contains(".for-shift-key")) {
            // 3-state Shift / Shifted / Caps Lock detection (layout tag + contentDescription + letter case)
            String desc = resolveKeyContentDescription(img);
            boolean parentCapsTag = false;
            boolean parentSelected = false;
            if (img.getParent() instanceof View parent) {
                Object pt = parent.getTag();
                if (pt instanceof String ps && ps.contains(".for-capslock-active")) {
                    parentCapsTag = true;
                }
                parentSelected = parent.isSelected();
            }
            boolean isCapsLocked = tag.contains(".for-capslock-active")
                    || parentCapsTag
                    || desc.contains("caps")
                    || desc.contains("lock")
                    || img.isSelected()
                    || parentSelected;
            boolean isShifted = lettersUppercase
                    || desc.contains("shift on")
                    || desc.contains("upper")
                    || img.isActivated();

            if (isCapsLocked) {
                iconType = CouiVectorIcons.ICON_SHIFT_LOCKED;
            } else if (isShifted) {
                iconType = CouiVectorIcons.ICON_SHIFT_ON;
            } else {
                iconType = CouiVectorIcons.ICON_SHIFT;
            }
            sizeDp = 26.5f; // +8% larger Shift icon
            // Visually center inside the narrower Shift keycap (inset.right has extra gap = keyGapDp)
            img.setTranslationX(-Math.round(keyGapDp * density) * 0.5f);
            state.shiftIconCanary = new WeakReference<>(img);
        } else if (isNavBackIcon(img)) {
            iconType = CouiVectorIcons.ICON_BACK_ARROW;
            sizeDp = 22.5f;
        } else if (tag.contains(".icon.for-function-key")) {
            String desc = resolveKeyContentDescription(img);
            if (desc.contains("emoji") || desc.contains("emoticon") || desc.contains("smiley")) {
                iconType = CouiVectorIcons.ICON_EMOJI;
                sizeDp = 23.5f;
            } else if (desc.contains("delete") || desc.contains("backspace")) {
                iconType = CouiVectorIcons.ICON_BACKSPACE;
                sizeDp = 26.5f; // +4% larger Backspace icon
                // Visually center inside the narrower Backspace keycap (inset.left has extra gap = keyGapDp)
                img.setTranslationX(Math.round(keyGapDp * density) * 0.5f);
            } else {
                // Fallback identification for bottom-row Emoji key (.keytop.for-bottom-key without .dark)
                if (img.getParent() instanceof View parent) {
                    Object pt = parent.getTag();
                    if (pt instanceof String pTag
                            && pTag.equals(".keytop.for-bottom-key")
                            && img.getWidth() > 0 && img.getHeight() > 0) {
                        iconType = CouiVectorIcons.ICON_EMOJI;
                        sizeDp = 23.5f;
                    }
                }
            }
        }

        if (iconType == 0) return false;

        Drawable cur = img.getDrawable();
        if (cur instanceof CouiVectorIcons.CouiIconDrawable existing && existing.getIconType() == iconType) {
            existing.setIconColor(iconColor);
            img.clearColorFilter();
            img.setImageTintList(null);
            return true;
        }

        if (!state.replacedIconDrawables.containsKey(img)) {
            state.replacedIconDrawables.put(img, cur);
        }
        if (!state.originalImageTints.containsKey(img)) {
            state.originalImageTints.put(img, img.getImageTintList());
        }
        CouiVectorIcons.CouiIconDrawable replacement = CouiVectorIcons.create(iconType, density, iconColor, sizeDp);
        img.clearColorFilter();
        img.setImageTintList(null);
        img.setImageDrawable(replacement);
        return true;
    }

    private static boolean isActiveVoiceMicButton(ImageView img, String tag, String desc) {
        if (tag.contains(".for-sticky-mic")
                || desc.contains("pause")
                || desc.contains("stop")
                || desc.contains("listening")) {
            return true;
        }
        View cur = img;
        for (int depth = 0; depth < 3 && cur != null; depth++) {
            if (cur.getParent() instanceof ViewGroup parent) {
                Object pt = parent.getTag();
                if (pt instanceof String ps && ps.contains(".for-sticky-mic")) {
                    return true;
                }
                for (int i = 0, c = parent.getChildCount(); i < c; i++) {
                    View sib = parent.getChildAt(i);
                    if (sib.getVisibility() != View.VISIBLE) continue;
                    Object st = sib.getTag();
                    if (st instanceof String s && (s.contains(".for-sticky-mic")
                            || s.contains(".voice-active-mic-circle")
                            || s.contains(".for-voice-ring")
                            || s.contains(".for-voice-animation"))) {
                        return true;
                    }
                }
                cur = parent;
            } else {
                break;
            }
        }
        return false;
    }

    private static boolean isNavBackIcon(ImageView img) {
        if (img.getParent() instanceof View parent) {
            Object pTag = parent.getTag();
            if (pTag instanceof String s
                    && (s.startsWith(".nav_back_key") || s.startsWith(".writing-tools-back-button"))) {
                String desc = resolveKeyContentDescription(img);
                if (desc.isEmpty() || desc.contains("back") || desc.contains("close")
                        || desc.contains("return") || desc.contains("exit")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String resolveKeyContentDescription(View view) {
        View cur = view;
        for (int depth = 0; depth < 3 && cur != null; depth++) {
            CharSequence cd = cur.getContentDescription();
            if (cd != null && cd.length() > 0) {
                return cd.toString().toLowerCase(Locale.US);
            }
            if (cur.getParent() instanceof View parent) {
                cur = parent;
            } else {
                break;
            }
        }
        return "";
    }

    private static boolean isBackgroundOrBorderImageView(
            ImageView img,
            boolean isKeyBgTarget,
            String tag,
            boolean isSpaceBar) {
        Drawable d = img.getDrawable();
        if (d == null || d instanceof CouiActionKeyDrawable || d instanceof CouiGlassKeyDrawable) {
            return true;
        }
        if (tag.contains(".background-icon") || tag.contains(".space_bar") || tag.contains(".keytop")
                || tag.contains(".for-voice-animation") || tag.contains(".for-voice-ring")) {
            return true;
        }
        if (isKeyBgTarget && !tag.contains(".icon")) {
            return true;
        }
        if (isSpaceBar && img.getHeight() > 0 && img.getWidth() > img.getHeight() * 1.6f) {
            return true;
        }
        return false;
    }

    private static void applySearchCard(
            View card,
            float keyRadiusPx,
            float keyLine,
            float keyGlow,
            ColorOs17Prefs.Config cfg,
            ColorOs17Palette palette,
            Typeface keyTypeface,
            float density,
            SessionState state) {
        if (card == null || card.getVisibility() != View.VISIBLE
                || card.getWidth() <= 0 || card.getHeight() <= 0) {
            return;
        }
        View glassTarget = card;
        if (card.getClass().getName().endsWith(".CardView")
                && card instanceof ViewGroup cg && cg.getChildCount() > 0) {
            clearCardViewChrome(card, state);
            glassTarget = cg.getChildAt(0);
        }
        float cardRadius = Math.max(keyRadiusPx, 16f * density);
        Drawable cur = glassTarget.getBackground();
        CouiGlassKeyDrawable glass;
        if (cur instanceof CouiGlassKeyDrawable existing) {
            glass = existing;
        } else {
            Rect pad = new Rect();
            boolean hasPad = cur != null && cur.getPadding(pad);
            glass = new CouiGlassKeyDrawable(
                    cur, CouiGlassKeyDrawable.ROLE_CHIP, density, new Rect(), pad, hasPad);
            if (!state.replacedBackgrounds.containsKey(glassTarget)) {
                state.replacedBackgrounds.put(glassTarget, cur);
            }
            glassTarget.setBackground(glass);
        }
        clearBackgroundTint(glassTarget, state);
        glass.updateStyle(
                palette.chipFill,
                palette.modifierActivatedFill,
                cardRadius,
                keyLine * 0.90f,
                keyGlow * 0.72f,
                palette.dark,
                palette.keyShadowColor,
                false,
                palette.configVersion);
        if (card instanceof ViewGroup cg) {
            for (int i = 0, c = cg.getChildCount(); i < c; i++) {
                View ch = cg.getChildAt(i);
                if (ch != glassTarget) {
                    clearNonGlassContainerTree(ch, state, 2);
                }
            }
        }
        if (glassTarget instanceof ViewGroup gg) {
            for (int i = 0, c = gg.getChildCount(); i < c; i++) {
                View ch = gg.getChildAt(i);
                clearNonGlassContainerTree(ch, state, 2);
            }
        }
        styleSearchCardDescendants(card, keyTypeface, palette.primaryText, palette.secondaryText, state);
    }

    private static void clearCardViewChrome(View card, SessionState state) {
        // CardView's setCardBackgroundColor/setCardElevation are R8-obfuscated in release Gboard
        // (renamed to a/c/d/e), so use public View SDK methods to clear opaque background & shadow.
        clearNonGlassBackground(card, state);
        clearElevationAndShadow(card, state);
    }

    private static boolean hasSearchCardAncestor(View view) {
        android.view.ViewParent p = view != null ? view.getParent() : null;
        for (int depth = 0; depth < 6 && p instanceof View pv; depth++) {
            Object rawTag = pv.getTag();
            if (rawTag instanceof String tag && hasToken(tag, ".expression-search-container")) {
                return true;
            }
            p = pv.getParent();
        }
        return false;
    }

    private static void styleSearchCardDescendants(
            View view,
            Typeface keyTypeface,
            int primaryColor,
            int secondaryColor,
            SessionState state) {
        if (view == null || view.getVisibility() != View.VISIBLE) return;
        Object rawTag = view.getTag();
        String tag = rawTag instanceof String s ? s : "";
        if (hasToken(tag, ".search-candidate-divider")) {
            if (view.getAlpha() > 0.16f) {
                if (!state.originalAlphas.containsKey(view)) {
                    state.originalAlphas.put(view, view.getAlpha());
                }
                view.setAlpha(0.14f);
            }
            return;
        }
        if (hasToken(tag, ".expression-search-box")) {
            makeInnerSurfaceTransparent(view, state);
            clearBackgroundTint(view, state);
            clearRedundantForeground(view, state);
        }
        if (view instanceof TextView tv) {
            if (keyTypeface != null) {
                applyKeyTypeface(tv, keyTypeface, state);
            }
            if (!state.originalTextColors.containsKey(tv)) {
                state.originalTextColors.put(tv, tv.getTextColors());
            }
            if (hasToken(tag, ".expression-search-entry-hint")) {
                tv.setTextColor(secondaryColor);
            } else {
                tv.setTextColor(primaryColor);
                tv.setHintTextColor(secondaryColor);
            }
        } else if (view instanceof ImageView img) {
            if (isPhotoContent(img, tag, null)) {
                return;
            }
            if (hasToken(tag, ".expression-query-candidate-icon")
                    || hasToken(tag, ".expression-query-autofill-icon")
                    || hasToken(tag, ".expression-search-result-icon")
                    || hasToken(tag, ".expression-search-entry-icon")) {
                if (!state.originalImageTints.containsKey(img)) {
                    state.originalImageTints.put(img, img.getImageTintList());
                }
                img.setImageTintList(ColorStateList.valueOf(secondaryColor));
                img.setColorFilter(secondaryColor, PorterDuff.Mode.SRC_IN);
            } else if (!isBackgroundOrBorderImageView(img, false, tag, false)) {
                if (!state.originalImageTints.containsKey(img)) {
                    state.originalImageTints.put(img, img.getImageTintList());
                }
                img.setImageTintList(ColorStateList.valueOf(primaryColor));
                img.setColorFilter(primaryColor, PorterDuff.Mode.SRC_IN);
            }
        } else if (view instanceof ViewGroup group) {
            for (int i = 0, c = group.getChildCount(); i < c; i++) {
                styleSearchCardDescendants(group.getChildAt(i), keyTypeface,
                        primaryColor, secondaryColor, state);
            }
        }
    }

    /**
     * Keeps the floating keyboard's bottom drag/dismiss strip transparent and aligned with our
     * active theme colors (res/K9G.xml @0x7f0b05bf & res/l8f.xml @0x7f0b05e7).
     */
    private static void styleFloatingDragChrome(
            ViewGroup root, ColorOs17Palette palette, SessionState state) {
        for (int i = 0, c = root.getChildCount(); i < c; i++) {
            View child = root.getChildAt(i);
            if (child == null || child.getVisibility() != View.VISIBLE) continue;
            if (child.getClass().getName().endsWith(".KeyboardHolder")) continue;
            Object rawTag = child.getTag();
            String tag = rawTag instanceof String s ? s : "";
            if (tag.contains(".keyboard-header-area") || tag.contains(".keyboard-body-area")) continue;
            if (child instanceof ViewGroup vg && child.getId() != View.NO_ID) {
                int id = child.getId();
                // Gboard floating bottom drag bar (0x7f0b05bf) / overlay resize handle (0x7f0b05e7)
                if (id == 0x7f0b05bf || id == 0x7f0b05e7) {
                    clearNonGlassContainerTree(vg, state, 2);
                    tintFloatingChromeIcons(vg, palette.secondaryText, state);
                    continue;
                }
                if (child instanceof android.widget.LinearLayout) {
                    styleFloatingDragChrome(vg, palette, state);
                }
            }
        }
    }

    private static void tintFloatingChromeIcons(View view, int tintColor, SessionState state) {
        if (view == null || view.getVisibility() != View.VISIBLE) return;
        if (view instanceof ImageView img) {
            if (!state.originalImageTints.containsKey(img)) {
                state.originalImageTints.put(img, img.getImageTintList());
            }
            img.setImageTintList(ColorStateList.valueOf(tintColor));
            img.setColorFilter(tintColor, PorterDuff.Mode.SRC_IN);
        } else if (view instanceof ViewGroup vg) {
            for (int i = 0, c = vg.getChildCount(); i < c; i++) {
                tintFloatingChromeIcons(vg.getChildAt(i), tintColor, state);
            }
        }
    }

    private static void styleHeaderDescendants(
            View view,
            boolean oppoIconsEnabled,
            boolean writingToolsGradient,
            boolean lettersUppercase,
            Typeface keyTypeface,
            int primaryColor,
            int secondaryColor,
            int keyGapDp,
            float density,
            SessionState state) {
        if (view == null || view.getVisibility() != View.VISIBLE) return;
        Object rawTag = view.getTag();
        String tag = rawTag instanceof String s ? s : "";
        if (tag.contains(".for-action-key")
                || hasToken(tag, ".expression-search-container")
                || hasToken(tag, ".search-candidate-divider")) return;
        if (view instanceof TextView tv) {
            if (keyTypeface != null) {
                applyKeyTypeface(tv, keyTypeface, state);
            }
            if (!state.originalTextColors.containsKey(tv)) {
                state.originalTextColors.put(tv, tv.getTextColors());
            }
            if (hasToken(tag, ".expression-search-entry-hint")) {
                tv.setTextColor(secondaryColor);
            } else {
                tv.setTextColor(primaryColor);
                if (tag.contains(".expression-search-query")) {
                    tv.setHintTextColor(secondaryColor);
                }
            }
            if (tag.contains(".for-candidate-key") || tag.contains("suggestion")) {
                state.candidateCanary = new WeakReference<>(tv);
            }
        } else if (view instanceof ImageView img) {
            if (!isKnownMonochromeIconTag(tag) && isPhotoContent(img, tag, null)) {
                clearIconTint(img, state);
                return;
            }
            if ((oppoIconsEnabled || writingToolsGradient)
                    && tryApplyOppoIcon(img, tag, primaryColor, oppoIconsEnabled,
                    writingToolsGradient, lettersUppercase, keyGapDp, density, state)) {
                return;
            }
            if (tag.contains(".divider.vertical.for-candidate-key")) {
                if (!state.originalImageTints.containsKey(img)) {
                    state.originalImageTints.put(img, img.getImageTintList());
                }
                int divColor = Color.argb(
                        Math.max(20, Color.alpha(secondaryColor) / 3),
                        Color.red(primaryColor), Color.green(primaryColor), Color.blue(primaryColor));
                img.setImageTintList(ColorStateList.valueOf(divColor));
                img.setColorFilter(divColor, PorterDuff.Mode.SRC_IN);
            } else if (hasToken(tag, ".expression-search-result-icon")
                    || hasToken(tag, ".expression-search-entry-icon")
                    || hasToken(tag, ".expression-query-candidate-icon")) {
                if (!state.originalImageTints.containsKey(img)) {
                    state.originalImageTints.put(img, img.getImageTintList());
                }
                img.setImageTintList(ColorStateList.valueOf(secondaryColor));
                img.setColorFilter(secondaryColor, PorterDuff.Mode.SRC_IN);
            } else if (!isBackgroundOrBorderImageView(img, false, tag, false)) {
                if (!state.originalImageTints.containsKey(img)) {
                    state.originalImageTints.put(img, img.getImageTintList());
                }
                img.setImageTintList(ColorStateList.valueOf(primaryColor));
                img.setColorFilter(primaryColor, PorterDuff.Mode.SRC_IN);
            }
        } else if (view instanceof ViewGroup group) {
            for (int i = 0, c = group.getChildCount(); i < c; i++) {
                styleHeaderDescendants(group.getChildAt(i), oppoIconsEnabled,
                        writingToolsGradient, lettersUppercase, keyTypeface, primaryColor,
                        secondaryColor, keyGapDp, density, state);
            }
        }
    }

    private static void restoreTintedViews(SessionState state) {
        if (!state.originalTextColors.isEmpty()) {
            for (Map.Entry<TextView, ColorStateList> e : state.originalTextColors.entrySet()) {
                try {
                    if (e.getValue() != null) {
                        e.getKey().setTextColor(e.getValue());
                    }
                } catch (Throwable ignored) {
                }
            }
            state.originalTextColors.clear();
        }
        if (!state.originalImageTints.isEmpty()) {
            for (Map.Entry<ImageView, ColorStateList> e : state.originalImageTints.entrySet()) {
                try {
                    ImageView img = e.getKey();
                    if (!(img.getDrawable() instanceof CouiVectorIcons.CouiIconDrawable)) {
                        img.clearColorFilter();
                        img.setImageTintList(e.getValue());
                    }
                } catch (Throwable ignored) {
                }
            }
            state.originalImageTints.clear();
        }
    }

    private static void restoreCustomIcons(SessionState state) {
        if (!state.replacedIconDrawables.isEmpty()) {
            for (Map.Entry<ImageView, Drawable> e : state.replacedIconDrawables.entrySet()) {
                try {
                    e.getKey().setTranslationX(0f);
                    e.getKey().setImageDrawable(e.getValue());
                } catch (Throwable ignored) {
                }
            }
            state.replacedIconDrawables.clear();
        }
    }

    private static void restoreTypefaces(SessionState state) {
        if (!state.originalTypefaces.isEmpty()) {
            for (Map.Entry<TextView, Typeface> e : state.originalTypefaces.entrySet()) {
                try {
                    e.getKey().setTypeface(e.getValue());
                } catch (Throwable ignored) {
                }
            }
            state.originalTypefaces.clear();
        }
    }

    private static Rect extractVisualInset(Drawable drawable, int role, float density) {
        Rect out = new Rect();
        Drawable cur = drawable;
        for (int depth = 0; depth < 8 && cur != null; depth++) {
            if (cur instanceof InsetDrawable inset) {
                Rect pad = new Rect();
                if (inset.getPadding(pad)) {
                    out.left += pad.left;
                    out.top += pad.top;
                    out.right += pad.right;
                    out.bottom += pad.bottom;
                }
                cur = inset.getDrawable();
            } else if (cur instanceof StateListDrawable sld) {
                cur = sld.getCurrent();
            } else if (cur instanceof RippleDrawable ripple) {
                Drawable bg = ripple.findDrawableByLayerId(android.R.id.background);
                if (bg == null || bg == cur) break;
                cur = bg;
            } else if (cur instanceof DrawableWrapper wrapper) {
                cur = wrapper.getDrawable();
            } else {
                break;
            }
        }
        if (role == CouiGlassKeyDrawable.ROLE_CIRCLE_PILL && out.isEmpty()) {
            int p = Math.round(0.5f * density);
            out.set(p, p, p, p);
        }
        return out;
    }

    private static View findKeyboardRoot(View scope) {
        View docked = findVisibleByTag(scope, DOCKED_ROOT_TAG);
        return docked != null ? docked : findVisibleByTag(scope, FLOATING_ROOT_TAG);
    }

    private static View findVisibleByTag(View view, String expectedTag) {
        if (view == null) return null;
        if (view instanceof ViewGroup
                && expectedTag.equals(view.getTag())
                && view.getVisibility() == View.VISIBLE
                && view.getWidth() > 0 && view.getHeight() > 0) {
            return view;
        }
        if (view instanceof ViewGroup group) {
            for (int i = 0, c = group.getChildCount(); i < c; i++) {
                View match = findVisibleByTag(group.getChildAt(i), expectedTag);
                if (match != null) return match;
            }
        }
        return null;
    }

    private static void scheduleHideGrace(View inputView, SessionState state) {
        state.hiding = true;
        cancelPendingCleanup(state);
        float scale = 1f;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                scale = android.animation.ValueAnimator.getDurationScale();
            }
        } catch (Throwable ignored) {
        }
        long delay = scale <= 0f ? 0L : Math.round(HIDE_GRACE_MS * scale);
        Runnable cleanup = () -> {
            state.hideCleanup = null;
            if (state.hiding) {
                detachPreDraw(state);
                restoreRootBottomHeight(state);
                state.qwertyRootHeight = 0;
                state.qwertySpanFromBottom = 0;
                state.savedNavGapPx = 0;
            }
        };
        state.hideCleanup = cleanup;
        if (delay <= 0L) {
            cleanup.run();
        } else {
            inputView.postDelayed(cleanup, delay);
        }
    }

    private static void cancelPendingCleanup(SessionState state) {
        if (state.hideCleanup != null && state.observedInputView != null) {
            state.observedInputView.removeCallbacks(state.hideCleanup);
        }
        state.hideCleanup = null;
    }

    private static void detachPreDraw(SessionState state) {
        if (state.vto != null) {
            try {
                if (state.vto.isAlive()) {
                    if (state.preDrawListener != null) {
                        state.vto.removeOnPreDrawListener(state.preDrawListener);
                    }
                    if (state.globalLayoutListener != null) {
                        state.vto.removeOnGlobalLayoutListener(state.globalLayoutListener);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        state.vto = null;
        state.preDrawListener = null;
        state.globalLayoutListener = null;
    }

    private static void restoreAllVisuals(SessionState state) {
        DampedSpringEngine.get().resetAll();
        SpacebarRamblerController.get().reset();
        removeBarLayoutListener(state);
        state.blurController.clearAll();
        restoreFloatingScrollRows(state);

        for (Map.Entry<View, Rect> e : state.originalPaddings.entrySet()) {
            try {
                Rect r = e.getValue();
                e.getKey().setPadding(r.left, r.top, r.right, r.bottom);
            } catch (Throwable ignored) {
            }
        }
        state.originalPaddings.clear();

        for (Map.Entry<View, Drawable> e : state.originalSurfaceBackgrounds.entrySet()) {
            try {
                e.getKey().setBackground(e.getValue());
            } catch (Throwable ignored) {
            }
        }
        state.originalSurfaceBackgrounds.clear();

        for (Map.Entry<View, Drawable> e : state.replacedBackgrounds.entrySet()) {
            try {
                e.getKey().setBackground(e.getValue());
            } catch (Throwable ignored) {
            }
        }
        state.replacedBackgrounds.clear();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            for (Map.Entry<View, Drawable> e : state.replacedForegrounds.entrySet()) {
                try {
                    e.getKey().setForeground(e.getValue());
                } catch (Throwable ignored) {
                }
            }
        }
        state.replacedForegrounds.clear();

        for (Map.Entry<ImageView, Drawable> e : state.replacedImageDrawables.entrySet()) {
            try {
                e.getKey().setImageDrawable(e.getValue());
            } catch (Throwable ignored) {
            }
        }
        state.replacedImageDrawables.clear();

        for (Map.Entry<View, Float> e : state.originalAlphas.entrySet()) {
            try {
                e.getKey().setAlpha(e.getValue());
            } catch (Throwable ignored) {
            }
        }
        state.originalAlphas.clear();

        for (Map.Entry<View, ColorStateList> e : state.originalBackgroundTints.entrySet()) {
            try {
                e.getKey().setBackgroundTintList(e.getValue());
            } catch (Throwable ignored) {
            }
        }
        state.originalBackgroundTints.clear();

        for (Map.Entry<View, Float> e : state.originalElevations.entrySet()) {
            try {
                e.getKey().setElevation(e.getValue());
            } catch (Throwable ignored) {
            }
        }
        state.originalElevations.clear();

        for (Map.Entry<View, Float> e : state.originalTranslationZs.entrySet()) {
            try {
                e.getKey().setTranslationZ(e.getValue());
            } catch (Throwable ignored) {
            }
        }
        state.originalTranslationZs.clear();

        for (Map.Entry<View, StateListAnimator> e : state.originalStateListAnimators.entrySet()) {
            try {
                e.getKey().setStateListAnimator(e.getValue());
            } catch (Throwable ignored) {
            }
        }
        state.originalStateListAnimators.clear();

        for (TextView tv : state.subLabelViews.keySet()) {
            try {
                tv.setAlpha(1f);
            } catch (Throwable ignored) {
            }
        }
        state.subLabelViews.clear();

        for (Map.Entry<TextView, Float> e : state.originalTextSizes.entrySet()) {
            try {
                e.getKey().setTextSize(TypedValue.COMPLEX_UNIT_PX, e.getValue());
            } catch (Throwable ignored) {
            }
        }
        state.originalTextSizes.clear();

        restoreCustomIcons(state);
        restoreTypefaces(state);
        restoreTintedViews(state);

        state.tintCanary = null;
        state.switchKeyCanary = null;
        state.candidateCanary = null;
        state.iconTintCanary = null;
        state.headerPillCanary = null;
        state.micIconCanary = null;
        state.entryIconCanary = null;
        state.shiftIconCanary = null;
        state.actionIconCanary = null;
        state.letterCaseCanary = null;
        state.appliedLettersUppercase = false;
        state.preDrawSkipCount = 0;
        state.appliedKeyGapDp = -1;
        state.appliedInputW = -1;
        state.appliedInputH = -1;
        state.appliedInputPadBottom = -1;
        state.lastMissingCanaryScanMs = 0L;
        state.scrollEdgeBlur.detachAll();
        state.targets.clear();
        state.wrapperClearTargets.clear();
        state.bodyAreas.clear();
        state.scrollablePanels.clear();
    }

    private static void teardownSession(View inputView, SessionState state) {
        cancelPendingCleanup(state);
        detachPreDraw(state);
        if (state.layoutListener != null) {
            try {
                inputView.removeOnLayoutChangeListener(state.layoutListener);
            } catch (Throwable ignored) {
            }
            state.layoutListener = null;
        }
        restoreAllVisuals(state);
    }

    private static final class TaggedTarget {
        final WeakReference<View> view;
        final String tag;
        final int kind;

        TaggedTarget(View view, String tag, int kind) {
            this.view = new WeakReference<>(view);
            this.tag = tag;
            this.kind = kind;
        }
    }

    private static final class ScrollRowSaved {
        final WeakReference<View> marginTarget;
        final int origTopMargin;
        final int origBottomMargin;
        final int origHeight;
        final int origPadLeft;
        final int origPadTop;
        final int origPadRight;
        final int origPadBottom;
        final boolean origClipToPadding;
        final boolean origClipChildren;
        int appliedTop;
        int appliedBottom;
        boolean initialTopSynced;
        int topSyncRetries;
        int lastClipTop = -1;
        int lastClipW = -1;
        int lastClipH = -1;

        ScrollRowSaved(
                View marginTarget,
                int origTopMargin,
                int origBottomMargin,
                int origHeight,
                int origPadLeft,
                int origPadTop,
                int origPadRight,
                int origPadBottom,
                boolean origClipToPadding,
                boolean origClipChildren) {
            this.marginTarget = new WeakReference<>(marginTarget);
            this.origTopMargin = origTopMargin;
            this.origBottomMargin = origBottomMargin;
            this.origHeight = origHeight;
            this.origPadLeft = origPadLeft;
            this.origPadTop = origPadTop;
            this.origPadRight = origPadRight;
            this.origPadBottom = origPadBottom;
            this.origClipToPadding = origClipToPadding;
            this.origClipChildren = origClipChildren;
        }
    }

    private static final class ClipSaved {
        final boolean origClipChildren;
        final boolean origClipToPadding;

        ClipSaved(boolean origClipChildren, boolean origClipToPadding) {
            this.origClipChildren = origClipChildren;
            this.origClipToPadding = origClipToPadding;
        }
    }

    private static final class SessionState {
        final ColorOs17BlurController blurController = new ColorOs17BlurController();
        final ScrollEdgeBlurController scrollEdgeBlur = new ScrollEdgeBlurController();
        final List<TaggedTarget> targets = new ArrayList<>(64);
        final List<WeakReference<View>> wrapperClearTargets = new ArrayList<>(8);
        final List<WeakReference<View>> bodyAreas = new ArrayList<>(4);
        final List<WeakReference<ViewGroup>> scrollablePanels = new ArrayList<>(4);
        final Map<ViewGroup, ScrollRowSaved> scrollRowStates = new IdentityHashMap<>();
        final Map<ViewGroup, ClipSaved> unclippedAncestors = new IdentityHashMap<>();
        final Map<ViewGroup, Integer> clearedAncestorPadBottoms = new IdentityHashMap<>();
        final Map<View, Float> liftedFloatingViews = new IdentityHashMap<>();
        final Map<View, Rect> originalPaddings = new IdentityHashMap<>();
        final Map<View, Float> originalAlphas = new IdentityHashMap<>();
        final Map<View, ColorStateList> originalBackgroundTints = new IdentityHashMap<>();
        final Map<View, Float> originalElevations = new IdentityHashMap<>();
        final Map<View, Float> originalTranslationZs = new IdentityHashMap<>();
        final Map<View, StateListAnimator> originalStateListAnimators = new IdentityHashMap<>();
        final Map<View, Drawable> originalSurfaceBackgrounds = new IdentityHashMap<>();
        final Map<View, Drawable> replacedBackgrounds = new IdentityHashMap<>();
        final Map<View, Drawable> replacedForegrounds = new IdentityHashMap<>();
        final Map<ImageView, Drawable> replacedImageDrawables = new IdentityHashMap<>();
        final Map<ImageView, Drawable> replacedIconDrawables = new IdentityHashMap<>();
        final Map<TextView, ColorStateList> originalTextColors = new IdentityHashMap<>();
        final Map<ImageView, ColorStateList> originalImageTints = new IdentityHashMap<>();
        final Map<TextView, Typeface> originalTypefaces = new IdentityHashMap<>();
        final Map<TextView, Float> originalTextSizes = new IdentityHashMap<>();
        final Map<TextView, Boolean> subLabelViews = new IdentityHashMap<>();

        View observedInputView;
        ViewGroup observedBar;
        View.OnLayoutChangeListener barLayoutListener;
        WeakReference<ViewGroup> accessPointsBar;
        WeakReference<View> mainHeaderArea;
        WeakReference<View> sizedRootRef;
        WeakReference<View> activeKitchenBarRef;
        WeakReference<View> activeKitchenSvRef;
        boolean activeKitchenIsAppBar;
        WeakReference<View> activeKitchenHeaderRef;
        int activeKitchenFallbackTop;
        float activeKitchenOrigAlpha = 1f;
        boolean hasActiveKitchenOrigAlpha;
        int lastKitchenClipTop = -1;
        int lastKitchenClipW = -1;
        int lastKitchenClipH = -1;
        float lastKitchenAlpha = -1f;
        final int[] tmpWinLoc = new int[2];
        final Map<View, Integer> extendedFooterContainers = new IdentityHashMap<>();
        final Map<View, Integer> extendedFooterAttempts = new IdentityHashMap<>();
        int origRootHeight;
        int extendedRootBottomPx;
        int qwertyRootHeight;
        int qwertySpanFromBottom;
        int savedNavGapPx;
        int lastTrackedInputW;

        ViewTreeObserver vto;
        ViewTreeObserver.OnPreDrawListener preDrawListener;
        ViewTreeObserver.OnGlobalLayoutListener globalLayoutListener;
        View.OnLayoutChangeListener layoutListener;
        WeakReference<View> keyboardRoot;
        WeakReference<TextView> tintCanary;
        WeakReference<TextView> switchKeyCanary;
        WeakReference<TextView> candidateCanary;
        WeakReference<ImageView> iconTintCanary;
        WeakReference<View> headerPillCanary;
        WeakReference<ImageView> micIconCanary;
        WeakReference<ImageView> entryIconCanary;
        WeakReference<ImageView> shiftIconCanary;
        WeakReference<ImageView> actionIconCanary;
        WeakReference<TextView> letterCaseCanary;

        boolean structureDirty = true;
        boolean hiding;
        boolean wasApplied;
        boolean appliedLettersUppercase;
        int preDrawSkipCount;
        int missingRootFrames;
        long lastMissingCanaryScanMs;
        Runnable hideCleanup;

        int appliedConfigVersion = -1;
        boolean appliedDark;
        int appliedAccent;
        int appliedEnterMode = -1;
        int appliedSidePaddingDp = -1;
        int appliedKeyGapDp = -1;
        int appliedFontScalePct = -1;
        int appliedRootW = -1;
        int appliedRootH = -1;
        int appliedInputW = -1;
        int appliedInputH = -1;
        int appliedInputPadBottom = -1;
    }
}
