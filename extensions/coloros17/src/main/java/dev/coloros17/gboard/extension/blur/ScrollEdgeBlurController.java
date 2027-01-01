package dev.coloros17.gboard.extension.blur;

import android.os.Build;
import android.view.Choreographer;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.AbsListView;
import android.widget.ScrollView;

import java.lang.ref.WeakReference;
import java.util.Iterator;
import java.util.Map;
import java.util.WeakHashMap;

import dev.coloros17.gboard.extension.drawable.ScrollEdgeBlurDrawable;

/**
 * Attaches and animates {@link ScrollEdgeBlurDrawable} overlays on vertically scrollable Gboard
 * panels (Emoji picker, Stickers, GIFs, Emoticons, Clipboard, Toolbox pages) using additive
 * {@link ViewTreeObserver.OnScrollChangedListener} hooks so Gboard's own scroll listeners remain
 * completely untouched.
 *
 * <p>Uses a single shared {@link Choreographer} frame loop only while edge blur intensities are
 * actively transitioning between visible and hidden states (zero idle frame overhead).
 */
public final class ScrollEdgeBlurController implements Choreographer.FrameCallback {
    private static final float MIN_WIDTH_DP = 160f;
    private static final float MIN_HEIGHT_DP = 88f;
    private static final float LERP_SPEED = 11.5f; // ~160ms silky edge fade-in/out

    private final WeakHashMap<ViewGroup, Entry> entries = new WeakHashMap<>();
    private boolean frameScheduled;
    private long lastFrameNanos;
    private int currentPanelFill;
    private boolean currentBlurEnabled = true;

    public static boolean isScrollableCandidate(View view, float density) {
        if (!(view instanceof ViewGroup vg)) return false;
        if (vg.getVisibility() != View.VISIBLE) return false;
        int minW = Math.round(MIN_WIDTH_DP * density);
        int minH = Math.round(MIN_HEIGHT_DP * density);
        if (vg.getWidth() < minW || vg.getHeight() < minH) return false;

        if (vg instanceof ScrollView || vg instanceof AbsListView) {
            return true;
        }
        String cls = vg.getClass().getName();
        return cls.contains("RecyclerView") || cls.contains("NestedScrollView");
    }

    public void attachOrUpdate(ViewGroup listView, int panelFillArgb, boolean enableBlur, float density) {
        attachOrUpdate(listView, panelFillArgb, enableBlur, density, 0f, 0f);
    }

    public void attachOrUpdate(
            ViewGroup listView,
            int panelFillArgb,
            boolean enableBlur,
            float density,
            float topBandPx,
            float bottomBandPx) {
        if (listView == null || !listView.isAttachedToWindow()) return;
        currentPanelFill = panelFillArgb;
        currentBlurEnabled = enableBlur;

        Entry entry = entries.get(listView);
        if (entry == null) {
            ScrollEdgeBlurDrawable drawable = new ScrollEdgeBlurDrawable(listView, density);
            drawable.setStyle(panelFillArgb, enableBlur);
            drawable.setBandHeights(topBandPx, bottomBandPx);
            try {
                listView.setVerticalFadingEdgeEnabled(false);
                listView.getOverlay().add(drawable);
            } catch (Throwable ignored) {
                return;
            }
            ViewTreeObserver vto = listView.getViewTreeObserver();
            ViewTreeObserver.OnScrollChangedListener scrollListener = () -> onScrollChanged(listView);
            if (vto != null && vto.isAlive()) {
                try {
                    vto.addOnScrollChangedListener(scrollListener);
                } catch (Throwable ignored) {
                    scrollListener = null;
                }
            } else {
                scrollListener = null;
            }
            entry = new Entry(listView, drawable, vto, scrollListener);
            entries.put(listView, entry);
        } else {
            entry.drawable.setStyle(panelFillArgb, enableBlur);
            entry.drawable.setBandHeights(topBandPx, bottomBandPx);
            if (entry.vto != listView.getViewTreeObserver()) {
                detachScrollListener(entry);
                ViewTreeObserver nextVto = listView.getViewTreeObserver();
                if (nextVto != null && nextVto.isAlive()) {
                    ViewTreeObserver.OnScrollChangedListener listener = () -> onScrollChanged(listView);
                    try {
                        nextVto.addOnScrollChangedListener(listener);
                        entry.vto = nextVto;
                        entry.scrollListener = listener;
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        // Sync target edge states immediately; animate if transitioning.
        refreshTargets(entry, listView, true);
    }

    public void setTopClip(ViewGroup listView, int clipTopPx, boolean suppressTopBlur) {
        if (listView == null) return;
        Entry entry = entries.get(listView);
        if (entry != null) {
            entry.drawable.setTopClip(clipTopPx, suppressTopBlur);
        }
    }

    public void updateStyleAll(int panelFillArgb, boolean enableBlur) {
        currentPanelFill = panelFillArgb;
        currentBlurEnabled = enableBlur;
        Iterator<Map.Entry<ViewGroup, Entry>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<ViewGroup, Entry> mapEntry = it.next();
            ViewGroup vg = mapEntry.getKey();
            Entry entry = mapEntry.getValue();
            if (vg == null || !vg.isAttachedToWindow()) {
                cleanupEntry(entry, vg);
                it.remove();
                continue;
            }
            entry.drawable.setStyle(panelFillArgb, enableBlur);
            refreshTargets(entry, vg, false);
        }
    }

    public void detachMissingOrDetached() {
        Iterator<Map.Entry<ViewGroup, Entry>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<ViewGroup, Entry> mapEntry = it.next();
            ViewGroup vg = mapEntry.getKey();
            Entry entry = mapEntry.getValue();
            if (vg == null || !vg.isAttachedToWindow() || vg.getVisibility() != View.VISIBLE) {
                cleanupEntry(entry, vg);
                it.remove();
            }
        }
    }

    public void detachAll() {
        if (frameScheduled) {
            Choreographer.getInstance().removeFrameCallback(this);
            frameScheduled = false;
        }
        lastFrameNanos = 0L;
        for (Map.Entry<ViewGroup, Entry> mapEntry : entries.entrySet()) {
            cleanupEntry(mapEntry.getValue(), mapEntry.getKey());
        }
        entries.clear();
    }

    private void onScrollChanged(ViewGroup listView) {
        Entry entry = entries.get(listView);
        if (entry == null) return;
        if (!listView.isAttachedToWindow() || listView.getVisibility() != View.VISIBLE) {
            cleanupEntry(entry, listView);
            entries.remove(listView);
            return;
        }
        entry.drawable.setStyle(currentPanelFill, currentBlurEnabled);
        refreshTargets(entry, listView, false);
        // Keep the live blurred edge synced with moving children on every scroll frame.
        if (!entry.drawable.isIdle() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            entry.drawable.invalidateSelf();
        }
    }

    private void refreshTargets(Entry entry, ViewGroup listView, boolean snapIfHidden) {
        boolean canUp = false;
        boolean canDown = false;
        try {
            canUp = listView.canScrollVertically(-1);
            canDown = listView.canScrollVertically(1);
        } catch (Throwable ignored) {
        }
        entry.targetTop = canUp ? 1f : 0f;
        entry.targetBottom = canDown ? 1f : 0f;

        if (snapIfHidden && entry.top == 0f && entry.bottom == 0f) {
            entry.top = entry.targetTop;
            entry.bottom = entry.targetBottom;
            entry.drawable.setEdgeStrengths(entry.top, entry.bottom);
            return;
        }

        if (Math.abs(entry.targetTop - entry.top) > 0.005f
                || Math.abs(entry.targetBottom - entry.bottom) > 0.005f) {
            scheduleFrameIfNeeded();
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
        float dt;
        if (lastFrameNanos == 0L) {
            dt = 1f / 60f;
        } else {
            dt = Math.min(0.05f, Math.max(0.001f, (frameTimeNanos - lastFrameNanos) / 1_000_000_000f));
        }
        lastFrameNanos = frameTimeNanos;

        float factor = 1f - (float) Math.exp(-LERP_SPEED * dt);
        boolean keepGoing = false;

        Iterator<Map.Entry<ViewGroup, Entry>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<ViewGroup, Entry> mapEntry = it.next();
            ViewGroup vg = mapEntry.getKey();
            Entry entry = mapEntry.getValue();
            if (vg == null || !vg.isAttachedToWindow() || vg.getVisibility() != View.VISIBLE) {
                cleanupEntry(entry, vg);
                it.remove();
                continue;
            }
            boolean canUp = false;
            boolean canDown = false;
            try {
                canUp = vg.canScrollVertically(-1);
                canDown = vg.canScrollVertically(1);
            } catch (Throwable ignored) {
            }
            entry.targetTop = canUp ? 1f : 0f;
            entry.targetBottom = canDown ? 1f : 0f;

            entry.top += (entry.targetTop - entry.top) * factor;
            entry.bottom += (entry.targetBottom - entry.bottom) * factor;

            if (Math.abs(entry.targetTop - entry.top) <= 0.005f) {
                entry.top = entry.targetTop;
            } else {
                keepGoing = true;
            }
            if (Math.abs(entry.targetBottom - entry.bottom) <= 0.005f) {
                entry.bottom = entry.targetBottom;
            } else {
                keepGoing = true;
            }

            entry.drawable.setEdgeStrengths(entry.top, entry.bottom);
        }

        if (keepGoing) {
            scheduleFrameIfNeeded();
        } else {
            lastFrameNanos = 0L;
        }
    }

    private static void detachScrollListener(Entry entry) {
        if (entry.vto != null && entry.scrollListener != null) {
            try {
                if (entry.vto.isAlive()) {
                    entry.vto.removeOnScrollChangedListener(entry.scrollListener);
                }
            } catch (Throwable ignored) {
            }
        }
        entry.vto = null;
        entry.scrollListener = null;
    }

    private static void cleanupEntry(Entry entry, ViewGroup vg) {
        detachScrollListener(entry);
        ViewGroup target = vg != null ? vg : entry.hostRef.get();
        if (target != null) {
            try {
                target.getOverlay().remove(entry.drawable);
            } catch (Throwable ignored) {
            }
        }
        entry.drawable.releaseResources();
    }

    private static final class Entry {
        final WeakReference<ViewGroup> hostRef;
        final ScrollEdgeBlurDrawable drawable;
        ViewTreeObserver vto;
        ViewTreeObserver.OnScrollChangedListener scrollListener;
        float top;
        float bottom;
        float targetTop;
        float targetBottom;

        Entry(
                ViewGroup host,
                ScrollEdgeBlurDrawable drawable,
                ViewTreeObserver vto,
                ViewTreeObserver.OnScrollChangedListener scrollListener) {
            this.hostRef = new WeakReference<>(host);
            this.drawable = drawable;
            this.vto = vto;
            this.scrollListener = scrollListener;
        }
    }
}
