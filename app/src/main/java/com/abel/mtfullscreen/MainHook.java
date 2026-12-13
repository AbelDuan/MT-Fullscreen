package com.abel.mtfullscreen;

import android.app.Activity;
import android.content.res.Configuration;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * MT Fullscreen —— 让美团 App 里的「店铺页 / 小程序页」在宽屏上铺满宽度。
 *
 * 根因（实测 View 树）
 * --------------------
 * 内屏 1672px（密度 2.1875 → 764dp）时，MSC 页面被装进「半屏」容器：
 *
 *   com.meituan.msc.modules.page.n           1672x2320
 *     android.view.View                      418x2320 @(0,0)    lp=418x0
 *     android.view.View                      418x2320 @(1254,0) lp=418x0
 *     com.meituan.msc.modules.page.view.f    836x2320  @(418,0)  lp=836x-1  <- 半宽
 *
 * 836 = 1672/2。页面里所有子视图都是 MATCH_PARENT，于是整页被压到 836px。
 *
 * 修法（三条腿，缺一不可）
 * ------------------------
 * 1) View.onAttachedToWindow：page.view.f 一挂到窗口就改宽（新开页面走这条）；
 * 2) View.setLayoutParams：任何人给 page.view.f 设 LP，宽度都改成 MATCH_PARENT
 *    （页面切换 / 换屏后 MSC 重设时走这条）；
 * 3) Activity.onResume / onConfigurationChanged：对已存在的实例补一次扫描
 *    （MSCActivity 复用实例时不走 onResume，所以这条只作补充）。
 *
 * 只写 lp.width，不碰 padding / margin / 子视图，MSC 自己的布局算法全部保留。
 */
public class MainHook extends XposedModule {

    private static final String TAG = "MTFullscreen";
    private static final String VERSION = "1.8.0";
    private static final String MT = "com.sankuai.meituan";
    private static final String PAGE_F = "com.meituan.msc.modules.page.view.f";
    /**
     * 新版店铺页（KKV / 商超模板）的容器：
     * com.meituan.msc.mmpviews.view.b，父级 com.meituan.msc.render.rn.j。
     * 它的 lp 已经是 MATCH_PARENT，但父级测量时只给 835px（屏宽一半），
     * 所以只能在 measure 阶段把 widthMeasureSpec 改成 EXACTLY(父宽)。
     */
    private static final String HALF = "com.meituan.msc.mmpviews.view.b";

    private static final long[] CHECK_AT = {300L, 800L, 1500L, 2500L, 4000L};

    /** 缓存 page.view.f 的 Class，避免每次 attach 都做字符串比较。 */
    private static volatile Class<?> sPageF;
    private static volatile Class<?> sHalf;
    private static int sProbeCount;

    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        if (!MT.equals(param.getPackageName())) {
            return;
        }
        log(Log.INFO, TAG, "loaded v" + VERSION + " in " + param.getPackageName());
        // 注意：onPackageLoaded 时美团的动态 dex 还没加载，Class.forName 必然失败。
        // 这里只做一次尝试，真正的解析放在 isPageF() 里惰性完成。
        hookAttach();
        hookLayoutPass();
        hookMeasure();
        hookLayoutParams();
        hookActivityLifecycle();
    }

    /**
     * 惰性判断：page.view.f 在 onPackageLoaded 时还不可解析（动态 dex），
     * 第一次遇到时按类名比较并缓存 Class，之后走引用比较。
     */
    private boolean isPageF(View v) {
        if (v == null) {
            return false;
        }
        Class<?> c = sPageF;
        if (c != null) {
            if (v.getClass() == c) {
                ensureMeasureHook(c);
                return true;
            }
            return false;
        }
        String n = v.getClass().getName();
        if (n.length() == PAGE_F.length() && PAGE_F.equals(n)) {
            sPageF = v.getClass();
            ensureMeasureHook(v.getClass());
            return true;
        }
        return false;
    }

    /** 新页面第一次挂窗口：这是最可靠的一次机会。 */
    private void hookAttach() {
        try {
            Method attach = View.class.getDeclaredMethod("onAttachedToWindow");
            hook(attach).intercept(chain -> {
                try {
                    Object self = chain.getThisObject();
                    if (isPageF((View) self)) {
                        widen((View) self, "attach");
                    }
                } catch (Throwable t) {
                    log(Log.ERROR, TAG, "attach hook: " + t);
                }
                return chain.proceed();
            });
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "hook onAttachedToWindow failed: " + t);
        }
    }

    /**
     * 兜底：page.view.f 已经存在、既不重新 attach 也不重设 LP 时（MSCActivity
     * 复用实例、页面在内存里留着），只能在它下一次布局之后发现「宽度还是父的一半」
     * 再改。这里幂等——宽度已经等于父宽就直接返回，不会来回触发布局。
     */
    private void hookLayoutPass() {
        try {
            Method onLayout = View.class.getDeclaredMethod("layout",
                    int.class, int.class, int.class, int.class);
            hook(onLayout).intercept(chain -> {
                Object r = chain.proceed();
                try {
                    View v = (View) chain.getThisObject();
                    probeHalf(v);
                    if (isPageF(v)) {
                        View parent = v.getParent() instanceof View ? (View) v.getParent() : null;
                        if (parent != null && parent.getWidth() > 0 && v.getWidth() != parent.getWidth()) {
                            widen(v, "layout");
                        }
                    }
                } catch (Throwable t) {
                    log(Log.ERROR, TAG, "layout hook: " + t);
                }
                return r;
            });
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "hook onLayout failed: " + t);
        }
    }

    /** 已挂过 onMeasure 的类。 */
    private static final java.util.Set<Class<?>> sMeasureHooked = new java.util.HashSet<>();

    /**
     * page.view.f 自己会 override onMeasure，把宽度量成「屏宽的一半」。
     * 只改 LayoutParams 不够——必须让它量出来等于父宽。
     */
    private void ensureMeasureHook(Class<?> c) {
        synchronized (sMeasureHooked) {
            if (!sMeasureHooked.add(c)) {
                return;
            }
        }
        try {
            Method m = c.getDeclaredMethod("onMeasure", int.class, int.class);
            m.setAccessible(true);
            hook(m).intercept(chain -> {
                Object r = chain.proceed();
                try {
                    View v = (View) chain.getThisObject();
                    View parent = v.getParent() instanceof View ? (View) v.getParent() : null;
                    if (parent != null) {
                        int pw = parent.getWidth();
                        if (pw > 0 && v.getMeasuredWidth() != pw) {
                            Method smd = View.class.getDeclaredMethod("setMeasuredDimension", int.class, int.class);
                            smd.setAccessible(true);
                            smd.invoke(v, pw, v.getMeasuredHeight());
                            log(Log.INFO, TAG, "measure " + c.getName() + " -> " + pw + "px");
                        }
                    }
                } catch (Throwable t) {
                    log(Log.ERROR, TAG, "onMeasure hook body: " + t);
                }
                return r;
            });
            log(Log.INFO, TAG, "hooked onMeasure: " + c.getName());
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "hook onMeasure failed: " + t);
        }
    }

    /** 探针：找出「宽度约为父宽一半」的容器，打印类名（每个类只打一次）。 */
    private static final java.util.Set<String> sHalfSeen = new java.util.HashSet<>();

    private static final java.util.Set<String> sDumped = new java.util.HashSet<>();

    private void dumpRnRoot(View v) {
        try {
            String cn = v.getClass().getName();
            if (!cn.equals("com.meituan.msc.render.rn.j")) {
                return;
            }
            synchronized (sDumped) {
                if (!sDumped.add(cn)) {
                    return;
                }
            }
            if (!(v instanceof ViewGroup)) {
                return;
            }
            ViewGroup g = (ViewGroup) v;
            log(Log.INFO, TAG, "RNROOT " + cn + " w=" + v.getWidth() + " children=" + g.getChildCount());
            for (int i = 0; i < Math.min(g.getChildCount(), 8); i++) {
                View c = g.getChildAt(i);
                log(Log.INFO, TAG, "  RNCHILD[" + i + "] " + c.getClass().getName()
                        + " w=" + c.getWidth() + " left=" + c.getLeft()
                        + " lpw=" + (c.getLayoutParams() == null ? -9 : c.getLayoutParams().width));
            }
        } catch (Throwable ignored) {
        }
    }

    private void probeHalf(View v) {
        dumpRnRoot(v);
        try {
            if (!(v.getParent() instanceof View)) {
                return;
            }
            View parent = (View) v.getParent();
            int pw = parent.getWidth();
            int w = v.getWidth();
            if (pw < 800 || w <= 0) {
                return;
            }
            if (w > pw * 0.45 && w < pw * 0.55) {
                String cn = v.getClass().getName();
                synchronized (sHalfSeen) {
                    if (!sHalfSeen.add(cn)) {
                        return;
                    }
                }
                log(Log.INFO, TAG, "HALF " + cn + " w=" + w + " parent=" + parent.getClass().getName()
                        + " pw=" + pw + " lpw=" + (v.getLayoutParams() == null ? -9 : v.getLayoutParams().width));
            }
        } catch (Throwable ignored) {
        }
    }

    private boolean isHalfContainer(View v) {
        if (v == null) {
            return false;
        }
        Class<?> c = sHalf;
        if (c != null) {
            return v.getClass() == c;
        }
        String n = v.getClass().getName();
        if (n.length() == HALF.length() && HALF.equals(n)) {
            sHalf = v.getClass();
            log(Log.INFO, TAG, "half container resolved: " + n);
            return true;
        }
        return false;
    }

    /**
     * 半宽容器自己 LP 是 MATCH_PARENT，宽度由父级 onMeasure 决定，
     * 所以只能在 measure 阶段换掉 widthMeasureSpec。
     */
    private void hookMeasure() {
        try {
            Method measure = View.class.getDeclaredMethod("measure", int.class, int.class);
            hook(measure).intercept(chain -> {
                try {
                    View v = (View) chain.getThisObject();
                    if (isHalfContainer(v)) {
                        View parent = v.getParent() instanceof View ? (View) v.getParent() : null;
                        if (parent != null && parent.getWidth() > 0) {
                            int spec = View.MeasureSpec.makeMeasureSpec(parent.getWidth(),
                                    View.MeasureSpec.EXACTLY);
                            Object arg1 = chain.getArg(1);
                            Object rr = chain.proceed(new Object[]{spec, arg1});
                            if (sProbeCount++ < 6) {
                                log(Log.INFO, TAG, "measure " + HALF + " spec=" + parent.getWidth()
                                        + " measured=" + v.getMeasuredWidth()
                                        + " top=" + v.getTop() + " left=" + v.getLeft()
                                        + " lpw=" + (v.getLayoutParams() == null ? -9 : v.getLayoutParams().width));
                                View p = parent;
                                for (int i = 0; i < 6 && p != null; i++) {
                                    log(Log.INFO, TAG, "   UP[" + i + "] " + p.getClass().getName()
                                            + " w=" + p.getWidth() + " lpw="
                                            + (p.getLayoutParams() == null ? -9 : p.getLayoutParams().width));
                                    p = p.getParent() instanceof View ? (View) p.getParent() : null;
                                }
                            }
                            return rr;
                        }
                    }
                } catch (Throwable t) {
                    log(Log.ERROR, TAG, "measure hook: " + t);
                }
                return chain.proceed();
            });
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "hook measure failed: " + t);
        }
    }

    /** 任何人给它设 LayoutParams，宽度都锁成 MATCH_PARENT。 */
    private void hookLayoutParams() {
        try {
            Method setLp = View.class.getDeclaredMethod("setLayoutParams", ViewGroup.LayoutParams.class);
            hook(setLp).intercept(chain -> {
                try {
                    Object self = chain.getThisObject();
                    if (isPageF((View) self)) {
                        Object arg = chain.getArgs().get(0);
                        if (arg instanceof ViewGroup.LayoutParams) {
                            ViewGroup.LayoutParams lp = (ViewGroup.LayoutParams) arg;
                            if (lp.width != ViewGroup.LayoutParams.MATCH_PARENT) {
                                lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                                log(Log.INFO, TAG, "setLayoutParams -> MATCH_PARENT");
                            }
                        }
                    }
                } catch (Throwable t) {
                    log(Log.ERROR, TAG, "setLayoutParams hook: " + t);
                }
                return chain.proceed();
            });
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "hook setLayoutParams failed: " + t);
        }
    }

    private void hookActivityLifecycle() {
        try {
            Method onResume = Activity.class.getDeclaredMethod("onResume");
            hook(onResume).intercept(chain -> {
                Object r = chain.proceed();
                schedule((Activity) chain.getThisObject());
                return r;
            });
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "hook onResume failed: " + t);
        }
        try {
            Method onCfg = Activity.class.getDeclaredMethod("onConfigurationChanged", Configuration.class);
            hook(onCfg).intercept(chain -> {
                Object r = chain.proceed();
                schedule((Activity) chain.getThisObject());
                return r;
            });
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "hook onConfigurationChanged failed: " + t);
        }
    }

    private void widen(View v, String from) {
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp != null && lp.width != ViewGroup.LayoutParams.MATCH_PARENT) {
            int old = lp.width;
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
            v.setLayoutParams(lp);
            log(Log.INFO, TAG, "widen(" + from + ") " + old + " -> MATCH_PARENT");
        }
    }

    private void schedule(Activity a) {
        if (a == null) {
            return;
        }
        final String cn = a.getClass().getName();
        if (!cn.startsWith("com.meituan")) {
            return;
        }
        final View decor;
        try {
            decor = a.getWindow() == null ? null : a.getWindow().getDecorView();
        } catch (Throwable t) {
            return;
        }
        if (decor == null) {
            return;
        }
        for (long d : CHECK_AT) {
            decor.postDelayed(() -> check(cn, decor), d);
        }
    }

    private void check(String cn, View decor) {
        try {
            View f = findByClass(decor, sPageF);
            if (f == null) {
                return;
            }
            ViewGroup.LayoutParams lp = f.getLayoutParams();
            if (lp != null && lp.width != ViewGroup.LayoutParams.MATCH_PARENT) {
                int old = lp.width;
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                f.setLayoutParams(lp);
                log(Log.INFO, TAG, "widen(" + cn + ") " + old + " -> MATCH_PARENT");
            }
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "check: " + t);
        }
    }

    private View findByClass(View root, Class<?> cls) {
        if (root == null || cls == null) {
            return null;
        }
        if (root.getClass() == cls) {
            return root;
        }
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0, n = g.getChildCount(); i < n; i++) {
                View r = findByClass(g.getChildAt(i), cls);
                if (r != null) {
                    return r;
                }
            }
        }
        return null;
    }
}
