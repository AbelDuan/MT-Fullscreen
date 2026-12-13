# MT Fullscreen

让美团 App（`com.sankuai.meituan`）里的**店铺页 / 小程序页**在折叠屏、平板这类宽屏上**铺满整块屏幕**的 LSPosed 模块（libxposed API 102）。

- 只改页面容器的宽度，不动 density、不动系统设置、不动美团自己的排版逻辑。
- 只作用于 `com.meituan.msc.modules.container.MSCActivity`，首页、搜索、订单等原生页面完全不受影响。

---

## 问题

在 Xiaomi 折叠屏内屏（1672×2364，density 350dpi / 2.1875，即 764dp 宽）上：

- **小象超市**首页、美团首页、外卖列表：铺满整宽，正常。
- **歪马送酒 / 沃尔玛送酒**这类店铺页：内容只占屏幕左边约一半（实测 830px），右边一大片空白，商品列表永远只有一列。

这不是「页面没做响应式」，而是美团把 MSC 页面装进了一个**半屏容器**里。

## 根因（实测 View 树）

MSCActivity 的 `decorView` 是满宽的（1672px），但页面本体被放进了 `com.meituan.msc.modules.page.n`：

```
com.android.internal.policy.DecorView                    1672x2364
  ...
    com.meituan.msc.modules.page.n                       1672x2320
      android.view.View                   418x2320 @(0,0)     lp=418x0
      android.view.View                   418x2320 @(1254,0)  lp=418x0
      com.meituan.msc.modules.page.view.f 836x2320  @(418,0)   lp=836x-1   <- 页面容器
        com.meituan.msc.modules.page.widget.j           836x2320
          com.meituan.msc.modules.page.render.webview.f 836x2320
            com.meituan.mtwebkit.MTWebView              836x2320
```

- `page.view.f` 的 `LayoutParams` 是 `RelativeLayout.LayoutParams(width = 836)`；
- `836 = 1672 / 2`，左右各 418px 是它给页面留的「边距」；
- 页面里所有东西（WebView、商品列表、底部栏）都是 `MATCH_PARENT`，所以整体被压到 836px 宽；
- 于是分类图标、商品卡片都按 380dp 左右排版，永远单列。

MSC 页面本身是「半屏容器 + 居中」的固定实现，与页面内容无关 —— 换哪家店、换哪个 tab 都一样。

## 修法

把 `page.view.f` 的宽度从 `836` 改成 `MATCH_PARENT`（= 父容器 `page.n` 的 1672px），子视图全部是 `MATCH_PARENT`，会自动跟着铺满。

模块做两层：

1. **源头拦截**：hook `View.setLayoutParams`，凡是给 `com.meituan.msc.modules.page.view.f` 设 LayoutParams 的调用，宽度一律改写为 `MATCH_PARENT`。
2. **存量修正**：`MSCActivity.onResume` / `onConfigurationChanged` 之后 300ms 检查一次已存在的实例，把宽度改回来；随后 2 秒内每 100ms 复查一次，确认没有被 MSC 自己改回去。

只写 `lp.width`，不碰 padding / margin / 子视图，MSC 自己的布局算法全部保留。

### 实测

改之前（v0.3 探针）：

```
page.f=836x2320 lp=836x-1
page.f lp class=android.widget.RelativeLayout$LayoutParams width=836 height=-1
```

改之后：

```
WIDEN before w=836 lpw=836
WIDEN t+0ms    w=1672 lpw=-1 left=0
WIDEN t+500ms  w=1672 lpw=-1 left=0
...
WIDEN t+5500ms w=1672 lpw=-1 left=0
```

宽度 1672、`left=0`、5.5 秒内没有被回弹；页面分类图标从 4 列变 5 列，商品区变两列，底部导航铺满。

## 安装

```bash
# 前提：LSPosed（android 15+ / API 102 模块），已开启 Zygisk，作用域勾选「美团」
adb install -r MTFullscreen-v1.0.0.apk
```

- 本机（Android 17 / LSPosed 2.2.2）模块 APK 必须 `minSdk 35` + `targetSdk 37`，否则会被**静默跳过**（管理器里能看到、开关也开着，但 logcat 里连模块自己的日志都没有）。本项目已按这个门槛构建。
- 安装后如果 LSPosed 的 `modules.apk_path` 滞后（`pm install -r` 会换 `/data/app/~~xxx` 目录），会出现「管理器里开关正常、模块不注入」：`logcat | grep MTFullscreen` 没有任何输出。处理办法是让 lspd 重新扫描模块表（重启 lspd 进程 / 系统软重启），或者把新 APK 复制回 `modules_config.db` 里记录的旧路径。

## 生效与验证

```bash
adb shell am force-stop com.sankuai.meituan
# 打开美团 → 歪马送酒 / 沃尔玛送酒
adb logcat -s LSPosedFramework | grep MTFullscreen
```

应该看到：

```
loaded v1.0.0 in com.sankuai.meituan
widen com.meituan.msc.modules.page.view.f -> MATCH_PARENT
```

页面随即铺满。

## 兼容性

- 目标：美团 `com.sankuai.meituan` 12.71.202（`versionCode 1200710202`）。
- 依赖的类名（`MSCActivity`、`page.view.f`）属于 MSC 容器，属于美团内部较稳定的框架层；大版本升级后如果改名，`grep MTFullscreen` 会没有输出或 `widen` 不出现，按上面的 View 树重新定位即可。
- 小屏手机、分屏、小窗下同样安全：`MATCH_PARENT` 只是等于父容器宽度，不会超过屏幕。

## 目录

```
app/src/main/java/com/abel/mtfullscreen/MainHook.java   模块主体
app/src/main/res/mipmap-*/ic_launcher.png              图标
app/src/main/resources/META-INF/xposed/                libxposed 元数据（module.prop / java_init.list / scope.list）
design/icon-1024.png                                   图标源文件
```

## 构建

本仓库用离线工具链构建（无 Gradle）：

```bash
/root/.dsh/toolchain/build-module.sh -p .
# 产物 dist/MTFullscreen-v1.0.0.apk
```

## 两种店铺模板

美团现在有**两套**店铺页容器，宽度限制的来源不一样：

| 模板 | 容器 | 机制 | 状态 |
|---|---|---|---|
| 老模板（歪马送酒、沃尔玛送酒等 MSC 店铺） | `com.meituan.msc.modules.page.view.f` | 父容器 `page.n` 把它的 `LayoutParams.width` 设成 `屏宽/2`（836px），两侧各留 418px 空 View | **已修**：把 LP 改成 `MATCH_PARENT`，实测 836 → 1672、left=0，页面铺满 |
| 新模板（KKV 这类 RN 店铺） | `com.meituan.msc.mmpviews.view.b`，父级 `render.rn.j` | LP 本来就是 `MATCH_PARENT`，但父级测量时只给 835px；View 层改宽后整条父链（`page.view.f` / `page.n`）都变 1672，**渲染内容仍画在左侧 835px 画布内** | **未修**：需要改 MSC 渲染层的 viewport 宽度，不是改 View 尺寸能解决的 |

## 版本

- `1.8.0` — 加 `View.measure` 层拦截（对 `mmpviews.view.b` 强制 `EXACTLY(父宽)`）+ `View.layout` 复查 + 半宽容器探针。
  实测：View 树全宽，但 KKV 的 RN 渲染内容仍在左侧 835px 画布内 —— 记录为已知限制。
- `1.1.0` — 修正触发条件：不再要求 Activity 必须是 `MSCActivity`（KKV 等店铺页用的是别的
  Activity 类名，v1.0 因此在那些页面一条 `widen` 都不会打）。改为对所有 `com.meituan.*`
  Activity 在 `onResume` / `onConfigurationChanged` 后按 300/800/1500/2500/4000ms 各查一次，
  并打印 `page.f absent` / 命中与改宽结果，便于定位是「类名不对」还是「没命中容器」。
- `1.0.0` — 首个可用版本：定位到 `page.view.f` 半屏容器，setLayoutParams 拦截 + onResume 复查；加入图标。
- `0.1.0`–`0.4.0` — 探针版本，用于打印 View 树与方法栈（`MainHook.java` 注释里保留了实测数据）。

## 已知坑

- 模块代码在**目标进程启动时**加载一次。`pm install -r` 之后必须
  `adb shell am force-stop com.sankuai.meituan` 再重开，否则跑的还是旧 dex。
- 判断注入是否成功，最便宜的是 `ls -lt /data/adb/lspd/log/`（文件名带 lspd 启动时间）
  加 `grep com.abel.mtfullscreen modules_*.log | tail`，看 `loaded v…` 的时间戳是否在重装之后。
- `/data/adb` 下的 `modules_config.db` 是 lspd 的权威配置：`apk_path` 要和 `pm path` 逐字符一致，
  `modules_state.enabled=1`，`scope` 里有 `com.sankuai.meituan`。三样都对才会注入。
