package bttv.glide;

import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Caps how often animated (WebP) emotes can make the chat redraw.
 *
 * Every animated emote invalidates the chat view on each of its own frames. With several
 * emotes running at different frame rates, the chat ends up redrawing on almost every vsync,
 * which competes with the video for UI-thread and RenderThread time and shows up as stutter
 * in a 60 fps stream.
 *
 * Invalidations from all emotes are collected and forwarded together at most once per
 * {@link #MIN_INTERVAL_MS}. Emote animation timing is unaffected (Glide keeps advancing
 * frames on its own schedule); only intermediate frames that would never be noticed are
 * skipped on screen.
 */
public final class EmoteFrameThrottle {
    /** ~30 redraws per second for animated emotes. */
    static final long MIN_INTERVAL_MS = 33;

    private static final Handler HANDLER = new Handler(Looper.getMainLooper());

    /**
     * Drawable#setCallback only keeps a weak reference to its callback, so the wrappers
     * must be kept alive here. Keyed weakly by drawable, so entries go away with the emote.
     */
    private static final Map<Drawable, ThrottledCallback> WRAPPERS =
            Collections.synchronizedMap(new WeakHashMap<Drawable, ThrottledCallback>());

    // main thread only
    private static final LinkedHashMap<Drawable, ThrottledCallback> pending = new LinkedHashMap<>();
    private static long lastFlush = 0;
    private static boolean flushScheduled = false;

    private static final Runnable FLUSH = new Runnable() {
        @Override
        public void run() {
            flushScheduled = false;
            flush();
        }
    };

    private EmoteFrameThrottle() {
    }

    /** Returns the callback to install on {@code drawable} instead of {@code original}. */
    public static Drawable.Callback wrap(Drawable drawable, Drawable.Callback original) {
        if (original == null || original instanceof ThrottledCallback) {
            return original;
        }
        synchronized (WRAPPERS) {
            ThrottledCallback existing = WRAPPERS.get(drawable);
            if (existing != null && existing.target.get() == original) {
                return existing;
            }
            ThrottledCallback wrapper = new ThrottledCallback(original);
            WRAPPERS.put(drawable, wrapper);
            return wrapper;
        }
    }

    static void request(final Drawable who, final ThrottledCallback cb) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            HANDLER.post(new Runnable() {
                @Override
                public void run() {
                    request(who, cb);
                }
            });
            return;
        }
        pending.put(who, cb);
        if (flushScheduled) {
            return;
        }
        long wait = lastFlush + MIN_INTERVAL_MS - SystemClock.uptimeMillis();
        if (wait <= 0) {
            flush();
        } else {
            flushScheduled = true;
            HANDLER.postDelayed(FLUSH, wait);
        }
    }

    private static void flush() {
        lastFlush = SystemClock.uptimeMillis();
        if (pending.isEmpty()) {
            return;
        }
        // copy first: forwarding can re-enter request()
        ArrayList<Map.Entry<Drawable, ThrottledCallback>> batch = new ArrayList<>(pending.entrySet());
        pending.clear();
        for (Map.Entry<Drawable, ThrottledCallback> e : batch) {
            e.getValue().forward(e.getKey());
        }
    }

    static final class ThrottledCallback implements Drawable.Callback {
        final WeakReference<Drawable.Callback> target;

        ThrottledCallback(Drawable.Callback target) {
            this.target = new WeakReference<>(target);
        }

        @Override
        public void invalidateDrawable(Drawable who) {
            request(who, this);
        }

        void forward(Drawable who) {
            Drawable.Callback cb = target.get();
            if (cb == null) {
                // The chat line is gone. Detach so the drawable stops animating instead of
                // decoding frames nobody will see.
                WRAPPERS.remove(who);
                who.setCallback(null);
                return;
            }
            // Same check WebpDrawable does on its own: if the callback chain no longer ends in
            // a view, stop animating (UrlDrawable restarts it when it is shown again).
            Drawable.Callback end = cb;
            while (end instanceof Drawable) {
                end = ((Drawable) end).getCallback();
            }
            if (end == null) {
                Webp.stopWebpDrawable(who);
                return;
            }
            cb.invalidateDrawable(who);
        }

        @Override
        public void scheduleDrawable(Drawable who, Runnable what, long when) {
            Drawable.Callback cb = target.get();
            if (cb != null) {
                cb.scheduleDrawable(who, what, when);
            }
        }

        @Override
        public void unscheduleDrawable(Drawable who, Runnable what) {
            Drawable.Callback cb = target.get();
            if (cb != null) {
                cb.unscheduleDrawable(who, what);
            }
        }
    }
}
