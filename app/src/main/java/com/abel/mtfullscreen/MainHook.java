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
 * 根因（实测）
 * ------------
 * 内屏 1672px（密度 2.1875 → 764dp）时，MSC 页面被装进「半屏」容器：
 *
 *   com.meituan.msc.modules.page.n           1672x2320
 *     android.view.View                      418x2320 @(0,0)    lp=418x0
 *     android.view.View                      418x2320 @(1254,0) lp=418x0
 *     com.meituan.msc.modules.page.view.f    836x2320  @(418,0)  lp=836x-1  <- 半宽
 *
 * 836 = 1672/2。页面里所有子视图都是 MATCH_PARENT，所以整页被压到 836px。
 *
 * 修法
 * ----
 * 1) hook View.setLayoutParams：凡是给 page.view.f 设 LP 的，宽度强制 MATCH_PARENT；
 * 2) onResume / onConfigurationChanged 之后在几个时间点复查已有实例
 *    （MSC 页面是异步搭树，首帧时 page.view.f 可能还没 add 进来）。
 */
public class MainHook extends XposedModule {

    private static final String TAG = "MTFullscreen";
    private static final String VERSION = "1.1.0";
    private static final String MT = "com.sankuai.meituan";
    private static final String PAGE_F = "com.meituan.msc.modules.page.view.f";

    /** 复查时间点（毫秒）：覆盖 MSC 异步建树的首屏窗口。 */
    private static final long[] CHECK_AT = {300L, 800L, 1500L, 2500L, 4000L};

    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        if (!MT.equals(param.getPackageName())) {
            return;
        }
        log(Log.INFO, TAG, "loaded v" + VERSION + " in " + param.getPackageName());
        hookLayoutParams();
        hookActivityLifecycle();
    }

    private void hookLayoutParams() {
        try {
            Method setLp = View.class.getDeclaredMethod("setLayoutParams", ViewGroup.LayoutParams.class);
            hook(setLp).intercept(chain -> {
                try {
                    Object self = chain.getThisObject();
                    if (self != null && PAGE_F.equals(self.getClass().getName())) {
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
            View f = findByClass(decor, PAGE_F);
            if (f == null) {
                log(Log.INFO, TAG, "check " + cn + ": page.f absent");
                return;
            }
            ViewGroup.LayoutParams lp = f.getLayoutParams();
            if (lp == null) {
                return;
            }
            if (lp.width != ViewGroup.LayoutParams.MATCH_PARENT) {
                int old = lp.width;
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                f.setLayoutParams(lp);
                log(Log.INFO, TAG, "widen " + cn + " page.f " + old + " -> MATCH_PARENT (now "
                        + f.getWidth() + "px)");
            }
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "check: " + t);
        }
    }

    private View findByClass(View root, String cls) {
        if (root == null) {
            return null;
        }
        if (cls.equals(root.getClass().getName())) {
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
