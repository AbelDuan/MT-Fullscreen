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
 * 背景
 * ----
 * 美团内屏 1672px（density 2.1875，764dp）时，「歪马送酒 / 沃尔玛送酒」这类
 * MSC 页面（com.meituan.msc.modules.container.MSCActivity）被装进了一个
 * 「半屏」容器里：
 *
 *   com.meituan.msc.modules.page.n           1672x2320  (占满)
 *     android.view.View                      418x2320 @(0,0)     lp=418x0
 *     android.view.View                      418x2320 @(1254,0)  lp=418x0
 *     com.meituan.msc.modules.page.view.f    836x2320  @(418,0)   lp=836x-1   <- 只有半宽
 *       com.meituan.msc.modules.page.widget.j / MTWebView 836x2320
 *
 * 836 = 1672 / 2，两侧各 418 的空 View 是它的「留白」。页面内容全部按 836px
 * 排版，所以商品列表只有一列、右边大片空白。
 *
 * 修法
 * ----
 * page.view.f 的 LayoutParams 是 RelativeLayout.LayoutParams(width=836)。
 * 本模块做两件事：
 *   1. hook View.setLayoutParams：凡是给 page.view.f 设 LP 的，宽度一律改成
 *      MATCH_PARENT —— 从源头挡住「设成半宽」的每一次调用；
 *   2. MSCActivity onResume / onConfigurationChanged 后再检查一次已有实例
 *      （防止 LP 早已设好、没有经过 setLayoutParams 的情况），随后 2 秒内
 *      每 100ms 复查一遍，确认没有被 MSC 自己改回去。
 *
 * 只改写宽度，不动 padding / margin / 子视图，MSC 自己的排版逻辑全部保留。
 */
public class MainHook extends XposedModule {

    private static final String TAG = "MTFullscreen";
    private static final String VERSION = "1.0.0";
    private static final String MT = "com.sankuai.meituan";
    private static final String MSC_ACTIVITY = "com.meituan.msc.modules.container.MSCActivity";
    private static final String PAGE_F = "com.meituan.msc.modules.page.view.f";

    /** onResume 之后多久做第一次检查（等首帧布局完成）。 */
    private static final long FIRST_CHECK_DELAY_MS = 300L;
    /** 复查次数与间隔：覆盖 MSC 首屏异步布局的窗口。 */
    private static final int RECHECK_TIMES = 20;
    private static final long RECHECK_INTERVAL_MS = 100L;

    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        if (!MT.equals(param.getPackageName())) {
            return;
        }
        log(Log.INFO, TAG, "loaded v" + VERSION + " in " + param.getPackageName());
        hookLayoutParams();
        hookActivityLifecycle();
    }

    /** 拦截给 page.view.f 设置的任何 LayoutParams，宽度强制 MATCH_PARENT。 */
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

    /** 页面打开 / 换屏后，对已存在的实例再做一次修正并复查。 */
    private void hookActivityLifecycle() {
        try {
            Method onResume = Activity.class.getDeclaredMethod("onResume");
            hook(onResume).intercept(chain -> {
                Object r = chain.proceed();
                scheduleFix((Activity) chain.getThisObject());
                return r;
            });
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "hook onResume failed: " + t);
        }
        try {
            Method onCfg = Activity.class.getDeclaredMethod("onConfigurationChanged", Configuration.class);
            hook(onCfg).intercept(chain -> {
                Object r = chain.proceed();
                scheduleFix((Activity) chain.getThisObject());
                return r;
            });
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "hook onConfigurationChanged failed: " + t);
        }
    }

    private void scheduleFix(Activity a) {
        if (a == null || !MSC_ACTIVITY.equals(a.getClass().getName())) {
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
        decor.postDelayed(() -> recheck(a, decor, RECHECK_TIMES), FIRST_CHECK_DELAY_MS);
    }

    private void recheck(Activity a, View decor, int left) {
        if (left <= 0) {
            return;
        }
        try {
            View f = findByClass(decor, PAGE_F);
            if (f != null) {
                ViewGroup.LayoutParams lp = f.getLayoutParams();
                if (lp != null && lp.width != ViewGroup.LayoutParams.MATCH_PARENT) {
                    lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                    f.setLayoutParams(lp);
                    log(Log.INFO, TAG, "widen " + PAGE_F + " -> MATCH_PARENT (was " + lp.width + ")");
                }
            }
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "recheck: " + t);
        }
        decor.postDelayed(() -> recheck(a, decor, left - 1), RECHECK_INTERVAL_MS);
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
