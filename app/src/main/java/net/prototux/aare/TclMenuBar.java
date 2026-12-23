package net.prototux.aare;

import android.app.Activity;
import android.app.Application;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;

import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Keeps the TCL flip phone's "MenuBar" out of every window of this app.
 *
 * <p>On this ROM every {@code Activity.setContentView()} adds TCL's own soft-key strip, an
 * {@code android.widget.MenuBar} (id {@code 0x01020062}, full width x 30 px, at the bottom), as the last, top-most
 * child of the DecorView. Its labels are filled only by apps that use TCL's private MenuBar API, so for us it is a
 * dead strip over the bottom of the screen. The app is built for this phone only, so this is always on:
 * <ol>
 *   <li>request TCL's window feature 15 ({@code FEATURE_NO_MENUBAR}) before the content is set;</li>
 *   <li>call {@code Activity.removeMenuBar()} after it;</li>
 *   <li>a layout-time guard sets any MenuBar that shows up again to GONE.</li>
 * </ol>
 * {@link #install} does this for every activity,. On any other phone each step is a harmless
 * no-op: an unused feature bit, a missing method, and no matching view.
 */
public final class TclMenuBar {
    /** TCL addition to {@code Window}: {@code FEATURE_MENUBAR = 14}, {@code FEATURE_NO_MENUBAR = 15}. */
    static final int FEATURE_NO_MENUBAR = 15;
    /** {@code com.android.internal.R.id.decor_menu_bar}. */
    static final int MENUBAR_ID = 0x01020062;

    private static final Set<Activity> GUARDED = Collections.newSetFromMap(new WeakHashMap<Activity, Boolean>());

    private TclMenuBar() {
    }

    /** Call once from {@code Application.onCreate}. */
    public static void install(Application app) {
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityPreCreated(Activity a, Bundle state) {
                // API 29+: before the activity's own onCreate, so before setContentView / setContent.
                beforeContent(a);
            }

            @Override
            public void onActivityCreated(Activity a, Bundle state) {
                // Older versions: from inside super.onCreate, still before the content in the usual order.
                if (Build.VERSION.SDK_INT < 29) beforeContent(a);
            }

            @Override
            public void onActivityPostCreated(Activity a, Bundle state) {
                afterContent(a);
            }

            @Override
            public void onActivityStarted(Activity a) {
            }

            @Override
            public void onActivityResumed(Activity a) {
                afterContent(a);
            }

            @Override
            public void onActivityPaused(Activity a) {
            }

            @Override
            public void onActivityStopped(Activity a) {
            }

            @Override
            public void onActivitySaveInstanceState(Activity a, Bundle state) {
            }

            @Override
            public void onActivityDestroyed(Activity a) {
                GUARDED.remove(a);
            }
        });
    }

    /** Call before the content is set. Throws nothing, also when the content is already set. */
    public static void beforeContent(Activity a) {
        try {
            a.requestWindowFeature(FEATURE_NO_MENUBAR);
        } catch (Throwable ignored) {
        }
    }

    /** Call after the content is set; safe to call again (one layout guard per activity). */
    public static void afterContent(final Activity a) {
        try {
            Activity.class.getMethod("removeMenuBar").invoke(a);
        } catch (Throwable ignored) {
        }
        hide(a);
        if (a.getWindow() == null || a.getWindow().peekDecorView() == null || !GUARDED.add(a)) return;
        try {
            a.getWindow().getDecorView().getViewTreeObserver().addOnGlobalLayoutListener(
                    new ViewTreeObserver.OnGlobalLayoutListener() {
                        @Override
                        public void onGlobalLayout() {
                            hide(a);
                        }
                    });
        } catch (Throwable ignored) {
            GUARDED.remove(a);
        }
    }

    /** Hides every TCL MenuBar in the window. Returns how many were visible. */
    public static int hide(Activity a) {
        if (a.getWindow() == null) return 0;
        View decor = a.getWindow().peekDecorView();
        return decor == null ? 0 : hideIn(decor);
    }

    private static int hideIn(View v) {
        if (isMenuBar(v)) {
            if (v.getVisibility() == View.GONE) {
                return 0;
            }
            v.setVisibility(View.GONE);
            return 1;
        }
        int n = 0;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                n += hideIn(g.getChildAt(i));
            }
        }
        return n;
    }

    static boolean isMenuBar(View v) {
        for (Class<?> c = v.getClass(); c != null; c = c.getSuperclass()) {
            if ("android.widget.MenuBar".equals(c.getName())) {
                return true;
            }
        }
        return v.getId() == MENUBAR_ID && v.getClass().getName().contains("MenuBar");
    }
}
