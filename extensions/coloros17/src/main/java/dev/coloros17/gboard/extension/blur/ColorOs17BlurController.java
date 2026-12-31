package dev.coloros17.gboard.extension.blur;

import android.app.Dialog;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.DrawableWrapper;
import android.graphics.drawable.GradientDrawable;
import android.inputmethodservice.InputMethodService;
import android.os.Build;
import android.util.Log;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.view.WindowManager;

import org.lsposed.hiddenapibypass.HiddenApiBypass;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import dev.coloros17.gboard.extension.drawable.BottomStripBlurDrawable;
import dev.coloros17.gboard.extension.drawable.CouiPanelContourDrawable;
import dev.coloros17.gboard.extension.drawable.SafeBlurLayerDrawable;
import dev.coloros17.gboard.extension.theme.ColorOs17Palette;
import dev.coloros17.gboard.extension.theme.ColorOs17Prefs;

/**
 * Standalone + Coexistent ColorOS 17 Live Cross-Window Backdrop Blur & Seamless Nav Strip Controller.
 *
 * - Standalone mode: installs software-safe BackgroundBlurDrawable via ViewRootImpl onto
 *   .keyboard-base-area, clips top corners to ColorOS 17 squircle/rounded radius, paints
 *   seamless blurred nav strip via BottomStripBlurDrawable on InputView (or DecorView fallback)
 *   covering any gap below keyboardRoot, and attaches the top luminous contour rim overlay.
 * - Coexistence mode: if jasonwu1994's GboardFrostedGlassRuntime is already active on
 *   .keyboard-base-area, preserves its blur layer (preventing double-blur) and layers our
 *   ColorOS 17 top contour rim overlay cleanly on top.
 */
public final class ColorOs17BlurController {
    private static final String TAG = "ColorOs17Blur";
    private static final int MAX_BLUR_FAILURES = 3;

    private static final AtomicBoolean HIDDEN_API_READY = new AtomicBoolean();
    private static final AtomicInteger BLUR_FAILURES = new AtomicInteger();

    private View blurRoot;
    private Object blurWindowToken;
    private Drawable originalRootBackground;
    private ViewOutlineProvider originalRootOutlineProvider;
    private boolean originalRootClipToOutline;
    private SafeBlurLayerDrawable compositeBackground;
    private Drawable rawBlurDrawable;
    private GradientDrawable panelTintDrawable;
    private int appliedBlurRadius = -1;
    private float appliedTopRadius = -1f;
    private float appliedBottomRadius = -1f;
    private int appliedPanelFill = 0;

    // Top luminous contour overlay on .keyboard-base-area
    private View contourHost;
    private CouiPanelContourDrawable panelContourOverlay;
    private final Rect contourBounds = new Rect();

    // Seamless blurred navigation bar strip mounted via View.setBackground on InputView (or DecorView fallback)
    private View navHostView;
    private Object navWindowToken;
    private Drawable navOriginalBackground;
    private BottomStripBlurDrawable navStripDrawable;
    private Drawable navRawBlurDrawable;
    private int navBlurRadius = -1;
    private int navAppliedStripTop = -1;
    private int navAppliedHostW = -1;
    private int navAppliedHostH = -1;
    private int navAppliedPanelFill = 0;
    private boolean navStripJoined;

    private boolean coexistingWithExternalBlur;
    private boolean firstCommitScheduled;

    @SuppressWarnings("deprecation")
    private static final int EDGE_FLAGS = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;

    // Saved IME window navigation bar state for clean restore when disabled
    private Window styledWindow;
    private int originalNavBarColor;
    private int originalNavBarDividerColor;
    private boolean hasOriginalNavBarDivider;
    private boolean originalDrawsSystemBarBgs;
    private boolean hasOriginalDrawsSystemBarBgs;
    private boolean originalTranslucentNav;
    private boolean hasOriginalTranslucentNav;
    private boolean originalNavBarContrastEnforced;
    private boolean hasOriginalNavBarContrast;
    private int originalSystemBarsAppearance;
    private boolean hasOriginalAppearance;
    private int originalSystemUiVisibility;
    private int addedEdgeFlags;
    private View originalNavBarBgView;
    private Drawable originalNavBarBgDrawable;
    private int appliedNavBarColor;
    private boolean appliedLightNavIcons;

    public boolean isCoexistingWithExternalBlur() {
        return coexistingWithExternalBlur;
    }

    public static boolean isCrossWindowBlurSupported(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || context == null) {
            return false;
        }
        try {
            WindowManager wm = context.getSystemService(WindowManager.class);
            return wm != null && wm.isCrossWindowBlurEnabled();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void ensureHiddenApiReady() {
        if (HIDDEN_API_READY.get()) return;
        try {
            HiddenApiBypass.addHiddenApiExemptions("L");
            HIDDEN_API_READY.set(true);
        } catch (Throwable failure) {
            Log.w(TAG, "HiddenApiBypass unavailable: " + failure.getClass().getSimpleName());
        }
    }

    public void apply(
            View inputView,
            View keyboardRoot,
            boolean isDocked,
            ColorOs17Prefs.Config cfg,
            ColorOs17Palette palette,
            float density) {
        if (keyboardRoot == null || !keyboardRoot.isAttachedToWindow()) {
            return;
        }
        int w = keyboardRoot.getWidth();
        int h = keyboardRoot.getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }

        ensureHiddenApiReady();

        // Check if jasonwu1994's Frosted Glass already owns the background blur layer.
        Drawable currentBg = keyboardRoot.getBackground();
        boolean externalBlur = isExternalFrostedBackground(currentBg);
        coexistingWithExternalBlur = externalBlur;

        float configuredTopR = cfg.panelCornerDp * density;
        float topRadius = externalBlur
                ? resolveExistingTopRadius(currentBg, configuredTopR)
                : configuredTopR;

        // Clear any legacy Window-level FLAG_BLUR_BEHIND so only our clipped surface blurs.
        Window window = resolveWindow(inputView);
        if (window != null) {
            try {
                WindowManager.LayoutParams lp = window.getAttributes();
                if (lp != null && (lp.flags & WindowManager.LayoutParams.FLAG_BLUR_BEHIND) != 0) {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND);
                }
            } catch (Throwable ignored) {
            }
        }

        boolean wantBlur = cfg.effectiveBlur(keyboardRoot.getContext())
                && isCrossWindowBlurSupported(keyboardRoot.getContext())
                && BLUR_FAILURES.get() < MAX_BLUR_FAILURES;

        if (!externalBlur) {
            boolean wantNav = isDocked && cfg.seamlessNavBar;
            float bottomRadius = isDocked ? 0f : topRadius;

            if (wantNav) {
                View targetHost = null;
                int stripTop = -1;
                int inputBelow = 0;
                int inputTop = resolveDockedNavStripTop(inputView, keyboardRoot, density);
                if (inputTop >= 0 && inputView != null) {
                    inputBelow = inputView.getHeight() - inputTop;
                    targetHost = inputView;
                    stripTop = inputTop;
                }
                if (window != null) {
                    View decor = window.peekDecorView();
                    if (decor != null && decor.isAttachedToWindow()) {
                        int decorTop = resolveDockedNavStripTop(decor, keyboardRoot, density);
                        if (decorTop >= 0) {
                            int decorBelow = decor.getHeight() - decorTop;
                            // Prefer DecorView on Android 14 when it extends farther below keyboardRoot than InputView.
                            if (decorBelow > inputBelow || targetHost == null) {
                                targetHost = decor;
                                stripTop = decorTop;
                            }
                        }
                    }
                }
                if (stripTop >= 0 && targetHost != null) {
                    navStripJoined = updateNavigationStrip(
                            targetHost, stripTop, wantBlur ? cfg.blurRadiusPx : 0, palette.panelFill);
                } else {
                    clearNavigationStrip();
                    navStripJoined = false;
                }
                boolean stripOwnsGlass = navStripJoined
                        && navStripDrawable != null
                        && (navStripDrawable.hasBlur() || !wantBlur);
                if (window != null) {
                    applyWindowNavBarStyle(
                            window,
                            stripOwnsGlass ? Color.TRANSPARENT : palette.panelFill,
                            !palette.dark,
                            true);
                }
            } else {
                clearNavigationStrip();
                navStripJoined = false;
                restoreWindowNavBarState();
            }

            applyRootGlassBackground(keyboardRoot, wantBlur ? cfg.blurRadiusPx : 0,
                    topRadius, bottomRadius, palette.panelFill);
        } else {
            // Defer blur & nav strip to external Frosted Glass, clean up ours if previously installed.
            restoreRootBackgroundIfOwned();
            clearNavigationStrip();
            restoreWindowNavBarState();
        }

        // Apply the top panel contour rim overlay in both standalone and coexisting modes.
        updatePanelContourOverlay(keyboardRoot, w, h, topRadius, cfg, palette, density);
    }

    /**
     * Returns {@code false} if the bottom navigation strip geometry, host background, or IME window
     * navigation bar styling has drifted since the last {@link #apply} call.
     */
    @SuppressWarnings("deprecation")
    public boolean isNavStateCurrent(
            View inputView,
            View keyboardRoot,
            ColorOs17Prefs.Config cfg,
            ColorOs17Palette palette,
            float density) {
        if (coexistingWithExternalBlur) return true;
        if (keyboardRoot == null || inputView == null) return false;
        boolean isDocked = ".keyboard-base-area.keyboard-outline".equals(keyboardRoot.getTag());
        boolean wantNav = isDocked && cfg.seamlessNavBar;
        if (!wantNav) {
            return navHostView == null && styledWindow == null;
        }

        Window window = resolveWindow(inputView);
        if (window != null) {
            if (styledWindow != window) return false;
            try {
                if (window.getNavigationBarColor() != appliedNavBarColor) return false;
                WindowManager.LayoutParams attrs = window.getAttributes();
                if (attrs != null && (attrs.flags & WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION) != 0) {
                    return false;
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                        && window.isNavigationBarContrastEnforced()) {
                    return false;
                }
                if (Build.VERSION.SDK_INT < 36) {
                    View decor = window.peekDecorView();
                    if (decor != null && (decor.getSystemUiVisibility() & EDGE_FLAGS) != EDGE_FLAGS) {
                        return false;
                    }
                }
                if (originalNavBarBgView != null && originalNavBarBgView.isAttachedToWindow()) {
                    Drawable navBg = originalNavBarBgView.getBackground();
                    if (!isTransparentOrNull(navBg)) return false;
                }
            } catch (Throwable ignored) {
            }
        }

        View expectedHost = null;
        int expectedTop = -1;
        int inputBelow = 0;
        int inputTop = resolveDockedNavStripTop(inputView, keyboardRoot, density);
        if (inputTop >= 0) {
            inputBelow = inputView.getHeight() - inputTop;
            expectedHost = inputView;
            expectedTop = inputTop;
        }
        if (window != null) {
            View decor = window.peekDecorView();
            if (decor != null && decor.isAttachedToWindow()) {
                int decorTop = resolveDockedNavStripTop(decor, keyboardRoot, density);
                if (decorTop >= 0) {
                    int decorBelow = decor.getHeight() - decorTop;
                    if (decorBelow > inputBelow || expectedHost == null) {
                        expectedHost = decor;
                        expectedTop = decorTop;
                    }
                }
            }
        }

        if (expectedTop >= 0) {
            if (!navStripJoined || navHostView != expectedHost || navStripDrawable == null) {
                return false;
            }
            if (expectedHost.getBackground() != navStripDrawable) {
                return false;
            }
            if (navAppliedStripTop != expectedTop
                    || navAppliedHostW != expectedHost.getWidth()
                    || navAppliedHostH != expectedHost.getHeight()
                    || navAppliedPanelFill != palette.panelFill) {
                return false;
            }
            boolean wantBlur = cfg.effectiveBlur(keyboardRoot.getContext())
                    && isCrossWindowBlurSupported(keyboardRoot.getContext())
                    && BLUR_FAILURES.get() < MAX_BLUR_FAILURES;
            if (wantBlur && !navStripDrawable.hasBlur()) {
                return false;
            }
            if (wantBlur && navBlurRadius != cfg.blurRadiusPx) {
                return false;
            }
            if (!wantBlur && navStripDrawable.hasBlur()) {
                return false;
            }
            return true;
        }
        return !navStripJoined && navHostView == null;
    }

    private void applyRootGlassBackground(
            View root,
            int blurRadiusPx,
            float topRadius,
            float bottomRadius,
            int panelFill) {
        Object token = root.getWindowToken();
        boolean rootChanged = (blurRoot != root)
                || (token != null && blurWindowToken != null && token != blurWindowToken)
                || (compositeBackground != null && root.getBackground() != compositeBackground);

        if (rootChanged) {
            restoreRootBackgroundIfOwned();
            blurRoot = root;
            blurWindowToken = token;
            originalRootBackground = root.getBackground();
            originalRootOutlineProvider = root.getOutlineProvider();
            originalRootClipToOutline = root.getClipToOutline();
            firstCommitScheduled = false;
        }

        if (panelTintDrawable == null) {
            panelTintDrawable = new GradientDrawable();
            panelTintDrawable.setShape(GradientDrawable.RECTANGLE);
        }
        if (appliedPanelFill != panelFill
                || Math.abs(appliedTopRadius - topRadius) >= 0.25f
                || Math.abs(appliedBottomRadius - bottomRadius) >= 0.25f) {
            panelTintDrawable.setColor(panelFill);
            panelTintDrawable.setCornerRadii(new float[]{
                    topRadius, topRadius,
                    topRadius, topRadius,
                    bottomRadius, bottomRadius,
                    bottomRadius, bottomRadius
            });
            appliedPanelFill = panelFill;
        }

        if (blurRadiusPx > 0) {
            if (rawBlurDrawable == null) {
                rawBlurDrawable = createBackgroundBlurDrawable(root, blurRadiusPx,
                        topRadius, topRadius, bottomRadius, bottomRadius);
            }
            if (rawBlurDrawable != null) {
                if (compositeBackground == null) {
                    compositeBackground = new SafeBlurLayerDrawable(rawBlurDrawable, panelTintDrawable);
                    compositeBackground.setBlurFailureListener(err -> {
                        BLUR_FAILURES.incrementAndGet();
                        Log.w(TAG, "BackgroundBlurDrawable draw failed; falling back", err);
                        root.post(this::restoreRootBackgroundIfOwned);
                    });
                }
                if (appliedBlurRadius != blurRadiusPx
                        || Math.abs(appliedTopRadius - topRadius) >= 0.25f
                        || Math.abs(appliedBottomRadius - bottomRadius) >= 0.25f) {
                    configureBlurDrawable(rawBlurDrawable, blurRadiusPx,
                            topRadius, topRadius, bottomRadius, bottomRadius);
                    compositeBackground.setCornerRadii(topRadius, topRadius, bottomRadius, bottomRadius);
                    appliedBlurRadius = blurRadiusPx;
                    appliedTopRadius = topRadius;
                    appliedBottomRadius = bottomRadius;
                }
                if (root.getBackground() != compositeBackground) {
                    root.setBackground(compositeBackground);
                    scheduleFirstBlurCommit(root);
                }
            } else {
                // Blur drawable unavailable on this device: apply frosted solid tint cleanly
                if (root.getBackground() != panelTintDrawable) {
                    root.setBackground(panelTintDrawable);
                }
                appliedTopRadius = topRadius;
                appliedBottomRadius = bottomRadius;
            }
        } else {
            // Solid tier: remove blur layer if active, keep rounded panel tint
            if (rawBlurDrawable != null) {
                try {
                    rawBlurDrawable.setVisible(false, false);
                } catch (Throwable ignored) {
                }
                rawBlurDrawable = null;
                compositeBackground = null;
                appliedBlurRadius = -1;
            }
            if (root.getBackground() != panelTintDrawable) {
                root.setBackground(panelTintDrawable);
            }
            appliedTopRadius = topRadius;
            appliedBottomRadius = bottomRadius;
        }

        // Clip panel children (header/body/candidates) cleanly to the rounded top panel outline
        applyRoundedClipOutline(root, topRadius, bottomRadius);
    }

    private void applyRoundedClipOutline(View root, float topRadius, float bottomRadius) {
        if (topRadius <= 0.5f && bottomRadius <= 0.5f) {
            return;
        }
        final float tr = topRadius;
        final float br = bottomRadius;
        if (!(root.getOutlineProvider() instanceof PanelClipOutlineProvider existing)
                || Math.abs(existing.topR - tr) >= 0.25f
                || Math.abs(existing.botR - br) >= 0.25f) {
            root.setOutlineProvider(new PanelClipOutlineProvider(tr, br));
            root.setClipToOutline(true);
            root.invalidateOutline();
        }
    }

    private void updatePanelContourOverlay(
            View root,
            int width,
            int height,
            float topRadius,
            ColorOs17Prefs.Config cfg,
            ColorOs17Palette palette,
            float density) {
        boolean showTopGlow = cfg.contourEnabled && cfg.panelTopGlowEnabled
                && (palette.panelContourLineAlpha > 0.005f || palette.panelInnerGlowAlpha > 0.005f);

        if (!showTopGlow) {
            clearPanelContourOverlay();
            return;
        }
        if (contourHost != root || panelContourOverlay == null) {
            clearPanelContourOverlay();
            contourHost = root;
            panelContourOverlay = new CouiPanelContourDrawable(density);
            contourBounds.set(0, 0, width, height);
            panelContourOverlay.setBounds(contourBounds);
            root.getOverlay().add(panelContourOverlay);
        } else if (contourBounds.width() != width || contourBounds.height() != height) {
            contourBounds.set(0, 0, width, height);
            panelContourOverlay.setBounds(contourBounds);
        }
        panelContourOverlay.updateStyle(
                topRadius,
                palette.panelContourLineAlpha,
                palette.panelInnerGlowAlpha,
                palette.dark,
                true);
    }

    private static boolean isTransparentOrNull(Drawable bg) {
        if (bg == null) return true;
        return bg instanceof ColorDrawable cd && Color.alpha(cd.getColor()) == 0;
    }

    /**
     * Resolves the top Y coordinate (in {@code host}'s local coordinates) of the bottom docked
     * navigation/dismiss strip that sits below {@code keyboardRoot}, or {@code -1} if none exists.
     */
    private static int resolveDockedNavStripTop(View host, View keyboardRoot, float density) {
        if (host == null || keyboardRoot == null) return -1;
        int hostH = host.getHeight();
        int hostW = host.getWidth();
        if (hostH <= 0 || hostW <= 0) return -1;

        int maxNav = Math.round(120f * density);
        int stripTop = hostH;

        int padBottom = host.getPaddingBottom();
        if (padBottom > 0 && padBottom <= maxNav) {
            stripTop = Math.min(stripTop, hostH - padBottom);
        }

        int[] hostLoc = new int[2];
        int[] rootLoc = new int[2];
        host.getLocationInWindow(hostLoc);
        keyboardRoot.getLocationInWindow(rootLoc);
        int rootBottomInHost = (rootLoc[1] - hostLoc[1]) + keyboardRoot.getHeight();
        int belowRoot = hostH - rootBottomInHost;
        if (belowRoot > 0 && belowRoot <= maxNav) {
            stripTop = Math.min(stripTop, rootBottomInHost);
        }

        return (stripTop >= 0 && stripTop < hostH) ? stripTop : -1;
    }

    private boolean updateNavigationStrip(View host, int stripTop, int blurRadiusPx, int panelFill) {
        try {
            int w = host.getWidth();
            int h = host.getHeight();
            if (stripTop < 0 || stripTop >= h || w <= 0 || h <= 0) {
                clearNavigationStrip();
                return false;
            }
            Object token = host.getWindowToken();
            boolean wantBlur = blurRadiusPx > 0;
            boolean needRecreate = (navHostView != host)
                    || (token != null && navWindowToken != null && token != navWindowToken)
                    || navStripDrawable == null
                    || host.getBackground() != navStripDrawable
                    || (wantBlur && !navStripDrawable.hasBlur())
                    || (!wantBlur && navStripDrawable.hasBlur());

            if (needRecreate) {
                Drawable preservedOrig = (navHostView == host && host.getBackground() == navStripDrawable)
                        ? navOriginalBackground
                        : host.getBackground();
                if (navHostView != null && navHostView != host) {
                    clearNavigationStrip();
                } else if (navRawBlurDrawable != null) {
                    try {
                        navRawBlurDrawable.setVisible(false, false);
                    } catch (Throwable ignored) {
                    }
                    navRawBlurDrawable = null;
                }

                Drawable blur = wantBlur
                        ? createBackgroundBlurDrawable(host, blurRadiusPx, 0f, 0f, 0f, 0f)
                        : null;
                ColorDrawable tint = new ColorDrawable(panelFill);
                BottomStripBlurDrawable strip = new BottomStripBlurDrawable(preservedOrig, blur, tint);
                strip.updateStrip(stripTop, w, h, panelFill);

                navHostView = host;
                navWindowToken = token;
                navOriginalBackground = preservedOrig;
                navRawBlurDrawable = blur;
                navStripDrawable = strip;
                navBlurRadius = blur != null ? blurRadiusPx : 0;
                navAppliedStripTop = stripTop;
                navAppliedHostW = w;
                navAppliedHostH = h;
                navAppliedPanelFill = panelFill;

                host.setBackground(strip);
                if (blur != null) {
                    scheduleFirstBlurCommit(host);
                }
            } else {
                if (navRawBlurDrawable != null && navBlurRadius != blurRadiusPx) {
                    configureBlurDrawable(navRawBlurDrawable, blurRadiusPx, 0f, 0f, 0f, 0f);
                    navBlurRadius = blurRadiusPx;
                }
                navStripDrawable.updateStrip(stripTop, w, h, panelFill);
                navAppliedStripTop = stripTop;
                navAppliedHostW = w;
                navAppliedHostH = h;
                navAppliedPanelFill = panelFill;
            }
            return true;
        } catch (Throwable ignored) {
            clearNavigationStrip();
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    private void applyWindowNavBarStyle(
            Window window, int navBarColor, boolean lightNavIcons, boolean enableEdgeToEdge) {
        try {
            if (styledWindow != window) {
                restoreWindowNavBarState();
                styledWindow = window;
                originalNavBarColor = window.getNavigationBarColor();
                WindowManager.LayoutParams attrs = window.getAttributes();
                if (attrs != null) {
                    originalDrawsSystemBarBgs =
                            (attrs.flags & WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS) != 0;
                    hasOriginalDrawsSystemBarBgs = true;
                    originalTranslucentNav =
                            (attrs.flags & WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION) != 0;
                    hasOriginalTranslucentNav = true;
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    originalNavBarDividerColor = window.getNavigationBarDividerColor();
                    hasOriginalNavBarDivider = true;
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    originalNavBarContrastEnforced = window.isNavigationBarContrastEnforced();
                    hasOriginalNavBarContrast = true;
                }
                View decor = window.peekDecorView();
                if (decor != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        android.view.WindowInsetsController ctrl = decor.getWindowInsetsController();
                        if (ctrl != null) {
                            originalSystemBarsAppearance = ctrl.getSystemBarsAppearance();
                            hasOriginalAppearance = true;
                        }
                    } else {
                        originalSystemUiVisibility = decor.getSystemUiVisibility();
                    }
                }
            }
            window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            if (window.getNavigationBarColor() != navBarColor) {
                window.setNavigationBarColor(navBarColor);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                if (window.getNavigationBarDividerColor() != Color.TRANSPARENT) {
                    window.setNavigationBarDividerColor(Color.TRANSPARENT);
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                window.setNavigationBarContrastEnforced(false);
            }
            appliedNavBarColor = navBarColor;
            appliedLightNavIcons = lightNavIcons;
            View decor = window.peekDecorView();
            if (decor != null) {
                // On Android < 16 (including Android 14), layout-hide-navigation lets the IME
                // window draw its blurred strip behind the dismiss/switcher navigation bar.
                if (enableEdgeToEdge && Build.VERSION.SDK_INT < 36) {
                    int vis = decor.getSystemUiVisibility();
                    int missing = EDGE_FLAGS & ~vis;
                    if (missing != 0) {
                        addedEdgeFlags |= missing;
                        decor.setSystemUiVisibility(vis | EDGE_FLAGS);
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    android.view.WindowInsetsController ctrl = decor.getWindowInsetsController();
                    if (ctrl != null) {
                        int flag = android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                        ctrl.setSystemBarsAppearance(lightNavIcons ? flag : 0, flag);
                    }
                } else {
                    int vis = decor.getSystemUiVisibility();
                    int flag = View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                    int next = lightNavIcons ? (vis | flag) : (vis & ~flag);
                    if (next != vis) {
                        decor.setSystemUiVisibility(next);
                    }
                }
                // Clear Android's default navigationBarBackground scrim when our blurred strip owns the area.
                View navBgView = decor.findViewById(android.R.id.navigationBarBackground);
                if (navBarColor == Color.TRANSPARENT && navBgView != null) {
                    if (originalNavBarBgView != navBgView) {
                        restoreNavBarBgView();
                        originalNavBarBgView = navBgView;
                        originalNavBarBgDrawable = navBgView.getBackground();
                    }
                    if (!isTransparentOrNull(navBgView.getBackground())) {
                        navBgView.setBackgroundColor(Color.TRANSPARENT);
                    }
                } else {
                    restoreNavBarBgView();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void restoreNavBarBgView() {
        if (originalNavBarBgView != null) {
            try {
                originalNavBarBgView.setBackground(originalNavBarBgDrawable);
            } catch (Throwable ignored) {
            }
            originalNavBarBgView = null;
            originalNavBarBgDrawable = null;
        }
    }

    @SuppressWarnings("deprecation")
    private void restoreWindowNavBarState() {
        restoreNavBarBgView();
        Window window = styledWindow;
        if (window == null) return;
        try {
            window.setNavigationBarColor(originalNavBarColor);
            if (hasOriginalTranslucentNav && originalTranslucentNav) {
                window.addFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
            }
            if (hasOriginalDrawsSystemBarBgs && !originalDrawsSystemBarBgs) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && hasOriginalNavBarDivider) {
                window.setNavigationBarDividerColor(originalNavBarDividerColor);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && hasOriginalNavBarContrast) {
                window.setNavigationBarContrastEnforced(originalNavBarContrastEnforced);
            }
            View decor = window.peekDecorView();
            if (decor != null) {
                if (addedEdgeFlags != 0) {
                    decor.setSystemUiVisibility(decor.getSystemUiVisibility() & ~addedEdgeFlags);
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasOriginalAppearance) {
                    android.view.WindowInsetsController ctrl = decor.getWindowInsetsController();
                    if (ctrl != null) {
                        int flag = android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                        ctrl.setSystemBarsAppearance(originalSystemBarsAppearance & flag, flag);
                    }
                } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                    decor.setSystemUiVisibility(originalSystemUiVisibility);
                }
            }
        } catch (Throwable ignored) {
        }
        styledWindow = null;
        hasOriginalDrawsSystemBarBgs = false;
        hasOriginalTranslucentNav = false;
        hasOriginalNavBarDivider = false;
        hasOriginalNavBarContrast = false;
        hasOriginalAppearance = false;
        addedEdgeFlags = 0;
        appliedNavBarColor = 0;
        appliedLightNavIcons = false;
    }

    private void scheduleFirstBlurCommit(View view) {
        if (firstCommitScheduled || view == null) return;
        firstCommitScheduled = true;
        view.postOnAnimation(() -> {
            firstCommitScheduled = false;
            try {
                if (view.isAttachedToWindow()) {
                    view.invalidate();
                    View rootView = view.getRootView();
                    if (rootView != null) rootView.invalidate();
                }
            } catch (Throwable ignored) {
            }
        });
    }

    public void clearAll() {
        clearPanelContourOverlay();
        clearNavigationStrip();
        restoreWindowNavBarState();
        restoreRootBackgroundIfOwned();
        coexistingWithExternalBlur = false;
    }

    private void clearPanelContourOverlay() {
        if (contourHost != null && panelContourOverlay != null) {
            try {
                contourHost.getOverlay().remove(panelContourOverlay);
            } catch (Throwable ignored) {
            }
        }
        contourHost = null;
        panelContourOverlay = null;
        contourBounds.setEmpty();
    }

    private void clearNavigationStrip() {
        if (navHostView != null) {
            try {
                if (navHostView.getBackground() == navStripDrawable) {
                    navHostView.setBackground(navOriginalBackground);
                }
                navHostView.invalidate();
            } catch (Throwable ignored) {
            }
        }
        if (navRawBlurDrawable != null) {
            try {
                navRawBlurDrawable.setVisible(false, false);
            } catch (Throwable ignored) {
            }
        }
        navHostView = null;
        navWindowToken = null;
        navOriginalBackground = null;
        navStripDrawable = null;
        navRawBlurDrawable = null;
        navBlurRadius = -1;
        navAppliedStripTop = -1;
        navAppliedHostW = -1;
        navAppliedHostH = -1;
        navAppliedPanelFill = 0;
        navStripJoined = false;
    }

    private void restoreRootBackgroundIfOwned() {
        if (blurRoot != null) {
            try {
                Drawable current = blurRoot.getBackground();
                if (current == compositeBackground || current == panelTintDrawable) {
                    blurRoot.setBackground(originalRootBackground);
                }
                if (blurRoot.getOutlineProvider() instanceof PanelClipOutlineProvider) {
                    blurRoot.setOutlineProvider(originalRootOutlineProvider);
                    blurRoot.setClipToOutline(originalRootClipToOutline);
                    blurRoot.invalidateOutline();
                }
                blurRoot.invalidate();
            } catch (Throwable ignored) {
            }
        }
        if (rawBlurDrawable != null) {
            try {
                rawBlurDrawable.setVisible(false, false);
            } catch (Throwable ignored) {
            }
        }
        blurRoot = null;
        blurWindowToken = null;
        originalRootBackground = null;
        originalRootOutlineProvider = null;
        compositeBackground = null;
        rawBlurDrawable = null;
        panelTintDrawable = null;
        appliedBlurRadius = -1;
        appliedTopRadius = -1f;
        appliedBottomRadius = -1f;
        appliedPanelFill = 0;
    }

    private static Drawable createBackgroundBlurDrawable(
            View target, int radiusPx, float tl, float tr, float bl, float br) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || target == null) return null;
        try {
            Method getViewRoot = View.class.getDeclaredMethod("getViewRootImpl");
            getViewRoot.setAccessible(true);
            Object viewRoot = getViewRoot.invoke(target);
            if (viewRoot == null) return null;
            Method create = viewRoot.getClass().getDeclaredMethod("createBackgroundBlurDrawable");
            create.setAccessible(true);
            Object obj = create.invoke(viewRoot);
            if (!(obj instanceof Drawable drawable)) return null;
            configureBlurDrawable(drawable, radiusPx, tl, tr, bl, br);
            drawable.setVisible(true, false);
            return drawable;
        } catch (Throwable err) {
            Log.w(TAG, "createBackgroundBlurDrawable unavailable: " + err.getClass().getSimpleName());
            return null;
        }
    }

    private static void configureBlurDrawable(
            Drawable drawable, int radiusPx, float tl, float tr, float bl, float br) {
        if (drawable == null) return;
        try {
            Method setRadius = drawable.getClass().getDeclaredMethod("setBlurRadius", int.class);
            setRadius.setAccessible(true);
            setRadius.invoke(drawable, radiusPx);
            try {
                Method setCorners = drawable.getClass().getDeclaredMethod(
                        "setCornerRadius", float.class, float.class, float.class, float.class);
                setCorners.setAccessible(true);
                setCorners.invoke(drawable, tl, tr, bl, br);
            } catch (NoSuchMethodException fallback) {
                Method setCorner = drawable.getClass().getDeclaredMethod("setCornerRadius", float.class);
                setCorner.setAccessible(true);
                setCorner.invoke(drawable, tl);
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean isExternalFrostedBackground(Drawable bg) {
        if (bg == null) return false;
        String name = bg.getClass().getName();
        return name.contains("GboardFrostedGlass") || name.contains("ThemeBlurBackground");
    }

    private static float resolveExistingTopRadius(Drawable bg, float fallback) {
        Drawable current = bg;
        for (int i = 0; i < 6 && current instanceof DrawableWrapper wrapper; i++) {
            current = wrapper.getDrawable();
        }
        if (current instanceof GradientDrawable gd) {
            try {
                float[] radii = gd.getCornerRadii();
                if (radii != null && radii.length >= 2 && radii[0] > 0f) {
                    return radii[0];
                }
                float r = gd.getCornerRadius();
                if (r > 0f) return r;
            } catch (Throwable ignored) {
            }
        }
        return fallback;
    }

    public static Window resolveWindow(View view) {
        if (view == null) return null;
        try {
            Context ctx = view.getContext();
            while (ctx instanceof ContextWrapper wrapper && ctx != wrapper.getBaseContext()) {
                if (ctx instanceof InputMethodService ims) {
                    Dialog dialog = ims.getWindow();
                    return dialog != null ? dialog.getWindow() : null;
                }
                ctx = wrapper.getBaseContext();
            }
            if (ctx instanceof InputMethodService ims) {
                Dialog dialog = ims.getWindow();
                return dialog != null ? dialog.getWindow() : null;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static final class PanelClipOutlineProvider extends ViewOutlineProvider {
        final float topR;
        final float botR;

        PanelClipOutlineProvider(float topR, float botR) {
            this.topR = topR;
            this.botR = botR;
        }

        @Override
        public void getOutline(View view, Outline outline) {
            int w = view.getWidth();
            int h = view.getHeight();
            if (w <= 0 || h <= 0) {
                outline.setEmpty();
                return;
            }
            if (Math.abs(topR - botR) < 0.5f) {
                outline.setRoundRect(0, 0, w, h, topR);
            } else if (botR <= 0.5f) {
                // Extend bottom beyond view height by topR so only top corners are rounded.
                // View clipping stays bounded by view height while top corners stay crisp!
                outline.setRoundRect(0, 0, w, h + Math.round(topR), topR);
            } else {
                outline.setRoundRect(0, 0, w, h, topR);
            }
        }
    }
}
