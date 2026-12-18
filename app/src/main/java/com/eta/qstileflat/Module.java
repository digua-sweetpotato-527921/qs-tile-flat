package com.eta.qstileflat;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.InsetDrawable;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Locale;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * QSTileFlat v2.5：控制中心磁贴视觉修正合集
 *  1. 磁贴开启不再整块背景变白，只保留图标着色变化；
 *  2. 图标着色经 vividColor 提亮提艳；卡片深色文字翻白；
 *  3. 「流量节省」磁贴图标内缩到正常占比（整合自 qstilefix 1.1）；
 *  4. 融合设备中心「小圈卡片」（device control item）的 bionics 样式换成官方
 *     MaterialToken 的默认 bionics 样式（MaterialTokenKt.getDefaultBionicsStyle()
 *     = BionicsStyle(DEFAULT_GLASS_TOKEN)），走标准 MiBackgroundStyle.setMiGlass
 *     通道 —— HyperLight 的柔光玻璃自定义（View.setMiGlass hook）随之接管；
 *  5. 离线设备置灰只压图标：原实现给 container 整枚 setAlpha(0.3) 把玻璃也压暗，
 *     改为 container 保持 1.0、把 0.3 下放给 container 的子视图（图标/文字等）。
 *
 * 静态作用域：META-INF/xposed/scope.list 只声明 com.android.systemui（系统界面）；
 * module.prop staticScope=true。插件 miui.systemui.plugin 与系统界面同属
 * android.uid.system，由 SystemUI 进程内动态加载，不需要单独勾选。
 *
 * 目标代码分两层：
 *  - 宿主 MiuiSystemUI.apk（com.android.systemui）：QSTileImpl$DrawableIcon 图标内缩；
 *  - 插件 miui.systemui.plugin（运行期动态加载）：背景/文字/图标色 hook，
 *    经 BaseDexClassLoader 构造器 + ClassLoader.loadClass 双路发现插件 loader。
 *
 * 兼容性审计（与 qstilefix 共存）：hook 目标类互不相交（宿主 DrawableIcon vs 插件
 * tileview）；图标内缩以 InsetDrawable 幂等（已包裹即放行），两模块同时启用也不会
 * 双重包裹；InsetDrawable 属 DrawableWrapper，setTint 转发给内层 drawable，与本模块
 * 图标着色不冲突。整合后可停用 qstilefix。
 *
 * 性能设计：hooksDone 一票短路（loadClass/类加载器构造 hook 首行单 volatile 读）；
 * 反射 Field 在装 hook 时解析；Resources.getColor 判定按 (Resources,id) 双层弱缓存，
 * 每个 id 只做一次 getResourceEntryName；热路径零日志（内缩仅前 3 次留验证日志）。
 */
public class Module extends XposedModule implements XposedModuleInterface {

    private static final String TAG = "QSTileFlat";
    private static final String TARGET_PKG = "com.android.systemui";

    // 插件类（miui.systemui.plugin）
    private static final String C_TOKEN = "miui.systemui.util.MiuiColorBlendToken";
    private static final String C_STYLE = "miui.systemui.util.MiBackgroundStyle";
    private static final String C_TILE_ICON = "miui.systemui.controlcenter.qs.tileview.QSTileItemIconView";
    private static final String C_CARD = "miui.systemui.controlcenter.qs.tileview.QSCardItemView";
    private static final String C_CARD_ICON = "miui.systemui.controlcenter.qs.tileview.QSCardItemIconView";

    /** 融合设备中心小圈卡片材质 token（deviceControlItemToken）的持有类与 token 类型。 */
    private static final String C_MATERIAL_TOKENS =
            "miui.systemui.controlcenter.material.ControlCenterMaterialTokens";
    private static final String C_MATERIAL_TOKEN = "miui.systemui.ui.material.MaterialToken";
    private static final String C_MATERIAL_TOKEN_KT = "miui.systemui.ui.material.MaterialTokenKt";

    /** 融合设备中心小圈卡片 ViewHolder：离线时把 container 整枚 alpha=0.3 → 改下放给子视图。 */
    private static final String C_DEVICE_VH =
            "miui.systemui.controlcenter.panel.main.devicecenter.devices.DeviceItemViewHolder";

    // 宿主类（MiuiSystemUI.apk）
    private static final String C_DRAWABLE_ICON = "com.android.systemui.qs.tileimpl.QSTileImpl$DrawableIcon";
    private static final String C_DRAWABLE_ICON_RES = "com.android.systemui.qs.tileimpl.QSTileImpl$DrawableIconWithRes";

    private static final String[] TARGETS = {C_TOKEN, C_STYLE, C_TILE_ICON, C_CARD, C_CARD_ICON,
            C_MATERIAL_TOKENS, C_DEVICE_VH};

    /** QSTileItemIconView 图标颜色字段（updateColor 全量写入，drawableTint 读取）。 */
    private static final String[] TILE_ICON_FIELDS = {
            "defaultIconColor", "defaultIconColorOff", "defaultIconColorUnavailable",
            "defaultIconColorRestrict", "paperModeTileIconColor", "miuiFlashlightTileIconColor",
            "powerSaferTileIconColor", "quietModeTileIconColor", "autoBrightnessTileIconColor",
            "miuiCellularTileIconColor", "muteTileIconColor"};

    /** QSCardItemIconView 图标颜色字段（updateResources 全量写入，setIcon 读取）。 */
    private static final String[] CARD_ICON_FIELDS = {
            "defaultIconColor", "defaultIconColorOff", "defaultIconColorUnavailable",
            "defaultIconColorRestricted"};

    /**
     * 流量节省图标内缩参数（沿用 qstilefix 1.1 实测值）：
     * 原始内容占比 0.7875 -> 目标占比 0.73（同面板其它图标 0.7~0.82）。
     * inset = round((w * 0.7875 / 0.73 - w) / 2)。
     */
    private static final double SAVER_CONTENT_RATIO = 0.7875;
    private static final double SAVER_TARGET_RATIO = 0.73;

    // ------------------------------------------------------------------ 状态

    /** 已装 hook 的插件类名（按名去重）。 */
    private final Set<String> hooked = ConcurrentHashMap.newKeySet();

    /** 融合设备中心柔光玻璃 token：构造一次复用；失败后不再重试（原 token 放行）。 */
    private volatile Object deviceGlassToken;
    private volatile boolean deviceGlassTokenFailed = false;

    /** 小圈卡片 ViewHolder -> binding -> container 的反射字段缓存（按运行时类，最多两套）。 */
    private static volatile Field deviceBindingField;
    private static volatile Field deviceContainerField;
    private static volatile Class<?> deviceBindingClass;

    /** DeviceInfoWrapper.getOnline()（离线置灰判定用，反射一次缓存）。 */
    private static volatile Method deviceGetOnlineMethod;

    /** 全部插件 hook 完成的快速标志：高频 hook 首行单 volatile 读短路。 */
    private volatile boolean hooksDone = false;

    /** loadClass 路径已扫过的 loader（弱引用），每 loader 只 Class.forName 一轮。 */
    private final Set<ClassLoader> sweptLoaders =
            Collections.newSetFromMap(Collections.synchronizedMap(new WeakHashMap<>()));

    private final AtomicBoolean discoveryInstalled = new AtomicBoolean(false);
    private final AtomicBoolean resourceHookInstalled = new AtomicBoolean(false);
    private final AtomicBoolean iconFixInstalled = new AtomicBoolean(false);
    private volatile boolean startLogged = false;

    private volatile String processName = "?";

    /**
     * Resources.getColor 命中判定缓存：Resources（弱引用）-> (id -> 是否图标开启色)。
     * 必须按 Resources 分域：宿主与插件的资源 id 命名空间独立，同一 id 值含义不同，
     * 单纯按 id 缓存会互相污染（v2.1 的 bug，v2.2 修复）。
     */
    private static final WeakHashMap<Resources, ConcurrentHashMap<Integer, Boolean>> COLOR_NAME_CACHE =
            new WeakHashMap<>();
    private static final int COLOR_NAME_CACHE_MAX = 512;

    /** 流量节省图标资源名判定缓存：Resources（弱引用）-> (id -> 是否 data_saver 图标)。 */
    private static final WeakHashMap<Resources, ConcurrentHashMap<Integer, Boolean>> SAVER_NAME_CACHE =
            new WeakHashMap<>();

    /** DrawableIcon 族 mId 字段缓存（按运行时类，只缓存命中）。 */
    private static final ConcurrentHashMap<Class<?>, Field> MID_CACHE = new ConcurrentHashMap<>();

    /** 内缩验证日志限流：只打前几次。 */
    private static final AtomicLong SAVER_LOG_COUNT = new AtomicLong();

    // ------------------------------------------------------------------ 入口

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        try {
            processName = param.getProcessName();
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onPackageLoaded(PackageLoadedParam param) {
        maybeStart(param.getPackageName(), param.getDefaultClassLoader());
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        maybeStart(param.getPackageName(), param.getClassLoader());
    }

    /** 各安装器自带守卫，可安全重入；双阶段回调各来一遍也只装一次。 */
    private synchronized void maybeStart(String pkg, ClassLoader cl) {
        if (!TARGET_PKG.equals(pkg)) return;
        if (!startLogged) {
            startLogged = true;
            log("start, process=" + processName);
        }
        installIconFix(cl);
        installResourceHook();
        installDiscovery();
        tryInstallAll(cl);
    }

    // ------------------------------------------------------- 资源级图标色

    /**
     * 资源级兜底：凡读 qs_*icon_enabled* 图标颜色，一律过 vividColor。
     * 判定按 (Resources, id) 缓存，稳态开销为两次 map 查询。
     */
    private void installResourceHook() {
        if (!resourceHookInstalled.compareAndSet(false, true)) return;
        try {
            Class<?> res = Class.forName("android.content.res.Resources");
            int n = 0;
            for (Method m : res.getDeclaredMethods()) {
                if (!"getColor".equals(m.getName())) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length >= 1 && ps[0] == int.class) {
                    hook(m, chain -> {
                        Object r = chain.proceed();
                        return transformColorResult(chain, r);
                    });
                    n++;
                }
            }
            log("Resources.getColor hooks installed (icon vivid) methods=" + n);
        } catch (Throwable t) {
            log("hook Resources.getColor failed: " + t);
        }
    }

    private static Object transformColorResult(XposedInterface.Chain chain, Object r) {
        try {
            if (!(r instanceof Integer)) return r;
            Object thiz = chain.getThisObject();
            if (!(thiz instanceof Resources)) return r;
            Resources res = (Resources) thiz;
            int id = (Integer) chain.getArg(0);
            Boolean target = lookupCached(COLOR_NAME_CACHE, res, id);
            if (target == null) {
                String name = null;
                try {
                    name = res.getResourceEntryName(id);
                } catch (Throwable ignored) {
                }
                target = name != null && name.contains("icon_enabled");
                putCached(COLOR_NAME_CACHE, res, id, target);
            }
            if (!target) return r;
            int v = (Integer) r;
            int nw = vividColor(v);
            return nw == v ? r : Integer.valueOf(nw);
        } catch (Throwable ignored) {
        }
        return r;
    }

    // ------------------------------------------------------- 流量节省图标内缩

    /**
     * 整合自 qstilefix 1.1（磁贴图标修正）：HyperOS「流量节省」磁贴图标（asset 画得比
     * 同面板其它图标大），在 DrawableIcon.getDrawable / getInvisibleDrawable 返回处
     * 用 InsetDrawable 内缩到目标占比。按资源名 qs_data_saver_icon_* 识别（跨
     * SystemUI 版本稳定，不依赖硬编码资源 id）；已 InsetDrawable 的结果直接放行（幂等）。
     */
    private void installIconFix(ClassLoader cl) {
        if (iconFixInstalled.get()) return;
        try {
            Class<?> base = Class.forName(C_DRAWABLE_ICON, false, cl);
            int n = 0;
            Method gd = findCtxMethod(base, "getDrawable");
            Method gid = findCtxMethod(base, "getInvisibleDrawable");
            if (gd != null) {
                hook(gd, Module::fixSaverIcon);
                n++;
            }
            if (gid != null) {
                hook(gid, Module::fixSaverIcon);
                n++;
            }
            // 子类覆写同名方法时补一路；InsetDrawable 幂等，双 hook 不会双包。
            try {
                Class<?> sub = Class.forName(C_DRAWABLE_ICON_RES, false, cl);
                Method sgd = findCtxMethod(sub, "getDrawable");
                Method sgid = findCtxMethod(sub, "getInvisibleDrawable");
                if (sgd != null && sgd.getDeclaringClass() != base) {
                    hook(sgd, Module::fixSaverIcon);
                    n++;
                }
                if (sgid != null && sgid.getDeclaringClass() != base) {
                    hook(sgid, Module::fixSaverIcon);
                    n++;
                }
            } catch (Throwable ignored) {
                // 无该子类的版本，仅 hook 基类即可
            }
            if (n > 0) {
                iconFixInstalled.set(true);
                log("QSTileImpl$DrawableIcon saver-icon fix installed: " + n);
            } else {
                // 方法没找到（loader 不对/版本差异）：不置位，留给下一次回调重试
                log("QSTileImpl$DrawableIcon saver-icon fix: no method hooked");
            }
        } catch (Throwable t) {
            log("install saver-icon fix failed: " + t);
        }
    }

    private static Object fixSaverIcon(XposedInterface.Chain chain) throws Throwable {
        Object r = chain.proceed();
        try {
            if (!(r instanceof Drawable)) return r;
            Drawable d = (Drawable) r;
            if (d instanceof InsetDrawable) return r;          // 幂等：已处理
            Object thiz = chain.getThisObject();
            if (thiz == null) return r;
            Object arg0 = chain.getArg(0);
            if (!(arg0 instanceof Context)) return r;
            int resId = mIdOf(thiz);
            if (resId == 0) return r;
            if (!isSaverIcon((Context) arg0, resId)) return r;
            int w = d.getIntrinsicWidth();
            int h = d.getIntrinsicHeight();
            if (w <= 0) w = 90;
            if (h <= 0) h = w;
            int inset = (int) Math.round((w * SAVER_CONTENT_RATIO / SAVER_TARGET_RATIO - w) / 2.0);
            if (inset < 0) inset = 0;
            InsetDrawable wrapped = new InsetDrawable(d, inset, inset, inset, inset);
            if (SAVER_LOG_COUNT.getAndIncrement() < 3) {
                logStatic("saver icon inset: id=0x" + Integer.toHexString(resId)
                        + " " + w + "x" + h + " inset=" + inset + "px");
            }
            return wrapped;
        } catch (Throwable ignored) {
        }
        return r;
    }

    /** Icon 子类上的 int mId 字段（资源 id），按运行时类缓存。 */
    private static int mIdOf(Object thiz) {
        try {
            Class<?> c = thiz.getClass();
            Field f = MID_CACHE.get(c);
            if (f == null) {
                f = findFieldUp(c, "mId");
                if (f == null || f.getType() != int.class) return 0;
                MID_CACHE.put(c, f);
            }
            return f.getInt(thiz);
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 资源名含 data_saver 即流量节省图标（qs_data_saver_icon_on/off）；按 (Resources,id) 缓存。 */
    private static boolean isSaverIcon(Context ctx, int resId) {
        try {
            Resources res = ctx.getResources();
            Boolean cached = lookupCached(SAVER_NAME_CACHE, res, resId);
            if (cached != null) return cached;
            String name = null;
            try {
                name = res.getResourceEntryName(resId);
            } catch (Throwable ignored) {
            }
            boolean yes = name != null && name.contains("data_saver");
            putCached(SAVER_NAME_CACHE, res, resId, yes);
            return yes;
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------- (Resources,id) 缓存

    private static Boolean lookupCached(
            WeakHashMap<Resources, ConcurrentHashMap<Integer, Boolean>> cache,
            Resources res, int id) {
        ConcurrentHashMap<Integer, Boolean> perRes;
        synchronized (cache) {
            perRes = cache.get(res);
        }
        return perRes != null ? perRes.get(id) : null;
    }

    private static void putCached(
            WeakHashMap<Resources, ConcurrentHashMap<Integer, Boolean>> cache,
            Resources res, int id, Boolean value) {
        synchronized (cache) {
            ConcurrentHashMap<Integer, Boolean> perRes = cache.get(res);
            if (perRes == null) {
                perRes = new ConcurrentHashMap<>();
                cache.put(res, perRes);
            }
            if (perRes.size() >= COLOR_NAME_CACHE_MAX) perRes.clear();
            perRes.put(id, value);
        }
    }

    // ------------------------------------------------------------------ 发现

    /**
     * 插件类发现（miui.systemui.plugin 由 SystemUI 用 PathClassLoader 动态加载）：
     *  (1) BaseDexClassLoader 构造器完成后按 loader.toString() 匹配插件 dexPath，
     *      命中即装齐（时序先于任何插件类被使用）；
     *  (2) ClassLoader.loadClass 兜底，按类名命中补装；loader 只扫一次。
     */
    private void installDiscovery() {
        if (!discoveryInstalled.compareAndSet(false, true)) return;

        try {
            Class<?> bdc = Class.forName("dalvik.system.BaseDexClassLoader");
            for (Constructor<?> ctor : bdc.getDeclaredConstructors()) {
                hook(ctor, chain -> {
                    Object r = chain.proceed();
                    if (hooksDone) return r;
                    try {
                        Object thiz = chain.getThisObject();
                        if (thiz instanceof ClassLoader && isPluginDex(String.valueOf(thiz))) {
                            log("plugin classloader found: " + thiz);
                            tryInstallAll((ClassLoader) thiz);
                        }
                    } catch (Throwable ignored) {
                    }
                    return r;
                }, true);
            }
            log("BaseDexClassLoader ctor hooks installed: "
                    + bdc.getDeclaredConstructors().length);
        } catch (Throwable t) {
            log("hook BaseDexClassLoader failed: " + t);
        }

        try {
            int n = 0;
            for (Method m : ClassLoader.class.getDeclaredMethods()) {
                if (!"loadClass".equals(m.getName())) continue;
                hook(m, chain -> {
                    Object r = chain.proceed();
                    if (hooksDone) return r;
                    try {
                        if (r instanceof Class) {
                            Class<?> c = (Class<?>) r;
                            String name = c.getName();
                            if (name.startsWith("miui.systemui.")
                                    || name.startsWith("com.android.systemui.plugins.")) {
                                tryInstallClass(c);
                                tryInstallAll(c.getClassLoader());
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    return r;
                }, true);
                n++;
            }
            log("ClassLoader.loadClass hooks installed: " + n);
        } catch (Throwable t) {
            log("hook ClassLoader.loadClass failed: " + t);
        }
    }

    private static boolean isPluginDex(String dex) {
        if (dex == null) return false;
        // 典型路径是小写包名，先走零分配的快路径；命中不了再按原语义小写兜底
        if (dex.contains("miui.systemui.plugin") || dex.contains("miuisystemuiplugin")) return true;
        String d = dex.toLowerCase(Locale.ROOT);
        return d.contains("miui.systemui.plugin") || d.contains("miuisystemuiplugin");
    }

    // ------------------------------------------------------------- 安装分发

    private void tryInstallAll(ClassLoader l) {
        if (l == null || hooksDone) return;
        if (!sweptLoaders.add(l)) return;            // 每个 loader 只扫一轮
        for (String n : TARGETS) {
            if (hooked.contains(n)) continue;
            try {
                Class<?> c = Class.forName(n, false, l);
                tryInstallClass(c);
            } catch (Throwable ignored) {
                // 该 loader 里没有这个类，正常
            }
        }
        // 找到了至少一个目标类 = 这就是插件 loader，缺的类属于该版本没有，别再扫了
        if (!hooked.isEmpty()) hooksDone = true;
    }

    private void tryInstallClass(Class<?> c) {
        String name = c.getName();
        if (!isTarget(name)) return;
        if (!hooked.add(name)) return;
        try {
            switch (name) {
                case C_TOKEN:
                    installToken(c);
                    break;
                case C_STYLE:
                    installStyle(c);
                    break;
                case C_TILE_ICON:
                    installTileIcon(c);
                    break;
                case C_CARD:
                    installCard(c);
                    break;
                case C_CARD_ICON:
                    installCardIcon(c);
                    break;
                case C_MATERIAL_TOKENS:
                    installMaterialTokens(c);
                    break;
                case C_DEVICE_VH:
                    installDeviceVH(c);
                    break;
                default:
                    break;
            }
        } catch (Throwable t) {
            log("install on " + name + " failed: " + t);
        }
        if (hooked.size() >= TARGETS.length) hooksDone = true;
    }

    private static boolean isTarget(String name) {
        for (String n : TARGETS) {
            if (n.equals(name)) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ 插件 hooks

    /** 开启态材质混合色 token -> 默认（关闭态）token。返回常量对象，缓存后免每次反射 invoke。 */
    private void installToken(Class<?> cls) {
        Method on = findMethod(cls, "getCC_TILE_ON_BLEND_COLORS", 0);
        Method def = findMethod(cls, "getCC_TILE_DEFAULT_BLEND_COLORS", 0);
        if (on == null || def == null) {
            log("token methods missing on " + cls);
            return;
        }
        def.setAccessible(true);
        final Object[] cache = new Object[1];
        hook(on, chain -> {
            Object c = cache[0];
            if (c != null) return c;
            try {
                Object v = def.invoke(chain.getThisObject());
                if (v != null) cache[0] = v;
                return v;
            } catch (Throwable t) {
                return chain.proceed();
            }
        });
        log("hooked MiuiColorBlendToken.getCC_TILE_ON_BLEND_COLORS");
    }

    /** 开启态玻璃 token -> 默认玻璃 token。同上，静态单例缓存。 */
    private void installStyle(Class<?> cls) {
        Method on = findMethod(cls, "getACTIVATED_GLASS_TOKEN", 0);
        Method def = findMethod(cls, "getDEFAULT_GLASS_TOKEN", 0);
        if (on == null || def == null) {
            log("glass methods missing on " + cls);
            return;
        }
        def.setAccessible(true);
        final Object[] cache = new Object[1];
        hook(on, chain -> {
            Object c = cache[0];
            if (c != null) return c;
            try {
                Object v = def.invoke(chain.getThisObject());
                if (v != null) cache[0] = v;
                return v;
            } catch (Throwable t) {
                return chain.proceed();
            }
        });
        log("hooked MiBackgroundStyle.getACTIVATED_GLASS_TOKEN");
    }

    /** 圆磁贴：开启态背景 -> 关闭态背景；图标颜色字段提亮提艳。 */
    private void installTileIcon(Class<?> cls) {
        Method active = findMethod(cls, "getActiveBackgroundDrawable", 1);
        Method disabled = findMethod(cls, "getDisabledBackgroundDrawable", 1);
        if (active == null || disabled == null) {
            log("bg methods missing on " + cls);
        } else {
            disabled.setAccessible(true);
            hook(active, chain -> {
                try {
                    return disabled.invoke(chain.getThisObject(), chain.getArg(0));
                } catch (Throwable t) {
                    return chain.proceed();
                }
            });
            log("hooked QSTileItemIconView.getActiveBackgroundDrawable");
        }

        final Field[] fields = resolveFields(cls, TILE_ICON_FIELDS);

        Method uc = findMethod(cls, "updateColor", 0);
        if (uc != null) {
            hook(uc, chain -> {
                Object r = chain.proceed();
                brightenFields(chain.getThisObject(), fields);
                return r;
            });
            log("hooked QSTileItemIconView.updateColor (icon brighten)");
        } else {
            log("updateColor missing on " + cls);
        }

        // drawableTint 是图标着色读色点：执行前刷一遍字段，兜住 updateColor
        // 在 hook 装上之前跑过的时序；稳态下字段已 vivid，setInt 零触发。
        Method dt = findMethod(cls, "drawableTint", 2);
        if (dt != null) {
            hook(dt, chain -> {
                brightenFields(chain.getThisObject(), fields);
                return chain.proceed();
            });
            log("hooked QSTileItemIconView.drawableTint (pre-brighten)");
        }
    }

    /** 卡片磁贴：开启态背景换关闭态背景副本 + 深色文字翻白。 */
    private void installCard(Class<?> cls) {
        Method setEnabled = findMethod(cls, "setEnabledBg", 1);
        Field disabledBg = findFieldUp(cls, "disabledBg");
        if (setEnabled != null && disabledBg != null) {
            disabledBg.setAccessible(true);
            hook(setEnabled, chain -> {
                try {
                    Object d = disabledBg.get(chain.getThisObject());
                    Object copy = cloneDrawable(d);
                    if (copy != null) return chain.proceed(new Object[]{copy});
                } catch (Throwable ignored) {
                }
                return chain.proceed();
            });
            log("hooked QSCardItemView.setEnabledBg");
        } else {
            log("setEnabledBg/disabledBg missing on " + cls);
        }

        Method updateState = findMethod(cls, "updateState", 3);
        if (updateState != null) {
            hook(updateState, chain -> {
                Object r = chain.proceed();
                sweepCardText(chain.getThisObject());
                return r;
            });
            log("hooked QSCardItemView.updateState");
        } else {
            log("updateState missing on " + cls);
        }

        // onConfigurationChanged 等路径会重刷文字外观，补一路兜底。
        Method uta = findMethod(cls, "updateTextAppearance", 0);
        if (uta != null) {
            hook(uta, chain -> {
                Object r = chain.proceed();
                sweepCardText(chain.getThisObject());
                return r;
            });
            log("hooked QSCardItemView.updateTextAppearance");
        }
    }

    /** 卡片图标（WLAN/流量卡等）：图标颜色字段提亮提艳。 */
    private void installCardIcon(Class<?> cls) {
        final Field[] fields = resolveFields(cls, CARD_ICON_FIELDS);

        Method ur = findMethod(cls, "updateResources", 0);
        if (ur != null) {
            hook(ur, chain -> {
                Object r = chain.proceed();
                brightenFields(chain.getThisObject(), fields);
                return r;
            });
            log("hooked QSCardItemIconView.updateResources (icon brighten)");
        } else {
            log("updateResources missing on " + cls);
        }

        Method si = findMethod(cls, "setIcon", 2);
        if (si != null) {
            hook(si, chain -> {
                brightenFields(chain.getThisObject(), fields);
                return chain.proceed();
            });
            log("hooked QSCardItemIconView.setIcon (pre-brighten)");
        }
    }

    // ------------------------------------------- 融合设备中心圆卡片柔光玻璃

    /**
     * 融合设备中心「小圈卡片」（device control item）：把 deviceControlItemToken 的
     * bionics 样式换成与 QS 磁贴同款的 BionicsStyle(DEFAULT_GLASS_TOKEN)。
     *
     * 原 token 的 solid / blend / bionics 三项都是 SolidColorStyle（纯色，bionics
     * 只是 #1fffffff 白底），「柔光玻璃」模式下圆卡片也不会变玻璃。换掉 bionics 后
     * MaterialBackgroundExt.setMaterialBackground 会在 bionics 模式走
     * BionicsStyle.apply → MiBackgroundStyle.setMiBackgroundStyle → setMiGlassCompat
     * → View.setMiGlass(float[42])，与 QS 磁贴完全同一条通道；HyperLight 柔光玻璃
     * 对 View.setMiGlass 的参数改写 hook 因而也能接管它（跟随其柔光玻璃自定义）。
     *
     * solid / blend / defaultDrawableRes / preActions 全部沿用原 token，不碰。
     */
    private void installMaterialTokens(Class<?> cls) {
        Method getter = findMethod(cls, "getDeviceControlItemToken", 0);
        if (getter == null) {
            log("getDeviceControlItemToken missing on " + cls);
            return;
        }
        final ClassLoader cl = cls.getClassLoader();
        hook(getter, chain -> {
            Object orig = chain.proceed();
            if (orig == null || deviceGlassTokenFailed) return orig;
            Object cached = deviceGlassToken;
            if (cached != null) return cached;
            synchronized (this) {
                if (deviceGlassToken != null) return deviceGlassToken;
                if (deviceGlassTokenFailed) return orig;
                try {
                    Object token = buildDeviceGlassToken(orig, cl);
                    deviceGlassToken = token;
                    log("device control item token -> default bionics glass");
                    return token;
                } catch (Throwable t) {
                    deviceGlassTokenFailed = true;
                    log("build device glass token failed: " + t);
                    return orig;
                }
            }
        });
        log("hooked ControlCenterMaterialTokens.getDeviceControlItemToken (device glass)");
    }

    /** 原 token 的 solid/blend/drawable/preActions + 系统默认 BionicsStyle 组一枚新 MaterialToken。 */
    private static Object buildDeviceGlassToken(Object orig, ClassLoader cl) throws Exception {
        Class<?> tokenCls = Class.forName(C_MATERIAL_TOKEN, false, cl);
        Class<?> styleCls = Class.forName("miui.systemui.ui.material.MaterialStyle", false, cl);
        Class<?> preCls = Class.forName("miui.systemui.ui.material.PreActions", false, cl);
        Class<?> ktCls = Class.forName(C_MATERIAL_TOKEN_KT, false, cl);

        Object bionics = ktCls.getMethod("getDefaultBionicsStyle").invoke(null);
        Object solid = tokenCls.getMethod("getSolid").invoke(orig);
        Object blend = tokenCls.getMethod("getBlend").invoke(orig);
        Object drawableRes = tokenCls.getMethod("getDefaultDrawableRes").invoke(orig);
        Object preActions = tokenCls.getMethod("getPreActions").invoke(orig);

        Constructor<?> ctor = tokenCls.getConstructor(
                styleCls, styleCls, styleCls, Integer.class, preCls);
        return ctor.newInstance(solid, blend, bionics, drawableRes, preActions);
    }

    // ------------------------------------------- 离线设备：只灰图标、不灰玻璃

    /**
     * 融合设备中心小圈卡片离线置灰修正。
     *
     * 原实现：bindDeviceInfo 里 getOnline()==false 时给 container（小圆卡的玻璃容器）
     * setAlpha(0.3f) —— 整枚压暗，柔光玻璃背景也跟着发灰发暗。
     * 这里在 bindDeviceInfo 返回后：container 的 alpha 保持 1.0，把 0.3 下放给
     * container 的直接子视图（full_icon / text_icon_container / indicator 等，
     * text_icon_container 内的文字、电量、指示点随父级 alpha 一起变淡），
     * 玻璃本身不再被压暗。在线时把子视图 alpha 还原为 1.0（复用该 ViewHolder 的
     * item 由离线变在线时不会残留 0.3）。
     *
     * 在线/离线必须读 DeviceInfoWrapper.getOnline()：不能拿 container.getAlpha()
     * 反推 —— 首次离线 bind 已把 container 的 alpha 从 0.3 改成 1.0，ViewHolder
     * 复用再次绑离线项时读到的是 1.0，会被误判成在线（v2.4 的 bug）。
     */
    private void installDeviceVH(Class<?> cls) {
        Method bind = findMethod(cls, "bindDeviceInfo", 2);
        if (bind == null) {
            log("bindDeviceInfo missing on " + cls);
            return;
        }
        hook(bind, chain -> {
            Object r = chain.proceed();
            try {
                fixOfflineDim(chain.getThisObject(), chain.getArg(0));
            } catch (Throwable ignored) {
            }
            return r;
        });
        log("hooked DeviceItemViewHolder.bindDeviceInfo (offline dim -> children)");
    }

    private static void fixOfflineDim(Object holder, Object wrapper) throws Exception {
        if (holder == null || wrapper == null) return;
        Boolean online = deviceOnline(wrapper);
        if (online == null) return;                 // 判定不了就维持原样（fail-safe）
        View container = deviceContainer(holder);
        if (container == null) return;
        if (online) {
            if (container.getAlpha() < 0.99f) container.setAlpha(1f);
            setChildrenAlpha(container, 1f);
        } else {
            if (container.getAlpha() != 1f) container.setAlpha(1f);
            setChildrenAlpha(container, 0.3f);
        }
    }

    /** DeviceInfoWrapper.getOnline()（反射 Method 一次缓存）。 */
    private static Boolean deviceOnline(Object wrapper) {
        try {
            Method m = deviceGetOnlineMethod;
            if (m == null) {
                m = findMethodUp(wrapper.getClass(), "getOnline", 0);
                if (m == null) return null;
                deviceGetOnlineMethod = m;
            }
            Object v = m.invoke(wrapper);
            return v instanceof Boolean ? (Boolean) v : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void setChildrenAlpha(View container, float alpha) {
        if (!(container instanceof ViewGroup)) return;
        ViewGroup vg = (ViewGroup) container;
        for (int i = 0, n = vg.getChildCount(); i < n; i++) {
            View child = vg.getChildAt(i);
            if (child != null && child.getAlpha() != alpha) child.setAlpha(alpha);
        }
    }

    /** holder.binding.container（反射字段按运行时类缓存一次）。 */
    private static View deviceContainer(Object holder) throws Exception {
        Class<?> hc = holder.getClass();
        Field bf = deviceBindingField;
        if (bf == null || bf.getDeclaringClass() != hc) {
            bf = findFieldUp(hc, "binding");
            if (bf == null) return null;
            deviceBindingField = bf;
            deviceContainerField = null;
            deviceBindingClass = null;
        }
        Object binding = bf.get(holder);
        if (binding == null) return null;
        Class<?> bc = binding.getClass();
        Field cf = deviceContainerField;
        if (cf == null || deviceBindingClass != bc) {
            cf = findFieldUp(bc, "container");
            if (cf == null) return null;
            deviceContainerField = cf;
            deviceBindingClass = bc;
        }
        Object c = cf.get(binding);
        return c instanceof View ? (View) c : null;
    }

    // ------------------------------------------------------------- 小工具

    /** 卡片里为白底设计的深色文字在玻璃底上不可读，遍历视图树翻成白色系（保 alpha）。 */
    private static void sweepCardText(Object card) {
        if (!(card instanceof View)) return;
        sweepTextDeep((View) card);
    }

    private static void sweepTextDeep(View v) {
        if (v instanceof TextView) {
            TextView tv = (TextView) v;
            int c = tv.getCurrentTextColor();
            int a = (c >>> 24) & 0xFF;
            int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
            double lum = 0.299 * r + 0.587 * g + 0.114 * b;
            if (a >= 0x40 && lum < 110) {
                tv.setTextColor((a << 24) | 0x00FFFFFF);
            }
        } else if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0, n = vg.getChildCount(); i < n; i++) {
                sweepTextDeep(vg.getChildAt(i));
            }
        }
    }

    /** 字段已在装 hook 期 resolve，稳态只做 getInt/比较；仅值变化时 setInt。 */
    private static void brightenFields(Object thiz, Field[] fields) {
        if (thiz == null) return;
        for (Field f : fields) {
            if (f == null) continue;
            try {
                int old = f.getInt(thiz);
                int nw = vividColor(old);
                if (old != nw) f.setInt(thiz, nw);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 图标颜色"电光"变换（纯 HSL）：色相不动，饱和度 0.98、亮度 >= 0.66。
     * HSL 的 L 调整不洗色度，亮而不灰。白/灰/近灰（饱和度 < 0.12）原样返回。alpha 不动。
     */
    private static int vividColor(int c) {
        int a = (c >>> 24) & 0xFF;
        float rf = ((c >> 16) & 0xFF) / 255f;
        float gf = ((c >> 8) & 0xFF) / 255f;
        float bf = (c & 0xFF) / 255f;
        float max = Math.max(rf, Math.max(gf, bf));
        float min = Math.min(rf, Math.min(gf, bf));
        float l = (max + min) / 2f;
        float h = 0f, s = 0f;
        if (max != min) {
            float d = max - min;
            s = l > 0.5f ? d / (2f - max - min) : d / (max + min);
            if (max == rf) h = ((gf - bf) / d) % 6f;
            else if (max == gf) h = (bf - rf) / d + 2f;
            else h = (rf - gf) / d + 4f;
            h /= 6f;
            if (h < 0f) h += 1f;
        }
        if (s < 0.12f) return c;
        s = 0.98f;
        l = Math.max(l, 0.66f);
        float q = l < 0.5f ? l * (1f + s) : l + s - l * s;
        float p = 2f * l - q;
        int nr = Math.round(hue2rgb(p, q, h + 1f / 3f) * 255f);
        int ng = Math.round(hue2rgb(p, q, h) * 255f);
        int nb = Math.round(hue2rgb(p, q, h - 1f / 3f) * 255f);
        return (a << 24) | (clamp255(nr) << 16) | (clamp255(ng) << 8) | clamp255(nb);
    }

    private static float hue2rgb(float p, float q, float t) {
        if (t < 0f) t += 1f;
        if (t > 1f) t -= 1f;
        if (t < 1f / 6f) return p + (q - p) * 6f * t;
        if (t < 1f / 2f) return q;
        if (t < 2f / 3f) return p + (q - p) * (2f / 3f - t) * 6f;
        return p;
    }

    private static int clamp255(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    /** 复制一份 drawable，避免与 disabledBg 共用实例（LayerDrawable 会互相改 alpha）。 */
    private static Object cloneDrawable(Object d) {
        if (d == null) return null;
        try {
            Object cs = d.getClass().getMethod("getConstantState").invoke(d);
            if (cs != null) {
                Object copy = cs.getClass().getMethod("newDrawable").invoke(cs);
                if (copy != null) {
                    copy.getClass().getMethod("mutate").invoke(copy);
                    return copy;
                }
            }
        } catch (Throwable ignored) {
        }
        return d;
    }

    /** 装 hook 期解析一次，热路径零反射查找。 */
    private static Field[] resolveFields(Class<?> cls, String... names) {
        Field[] out = new Field[names.length];
        for (int i = 0; i < names.length; i++) {
            out[i] = findFieldUp(cls, names[i]);
        }
        return out;
    }

    /** 匹配 (Context) 单参方法，避免同名不同签名误 hook。 */
    private static Method findCtxMethod(Class<?> c, String name) {
        if (c == null) return null;
        try {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterTypes().length == 1
                        && m.getParameterTypes()[0] == Context.class) {
                    m.setAccessible(true);
                    return m;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Method findMethod(Class<?> c, String name, int arity) {
        if (c == null) return null;
        try {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterTypes().length == arity) {
                    m.setAccessible(true);
                    return m;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 含父类查找（getDeclaredMethods 不含继承方法）。 */
    private static Method findMethodUp(Class<?> c, String name, int arity) {
        while (c != null && c != Object.class) {
            Method m = findMethod(c, name, arity);
            if (m != null) return m;
            c = c.getSuperclass();
        }
        return null;
    }

    /** 含父类查找（getDeclaredField 不查继承字段）。 */
    private static Field findFieldUp(Class<?> c, String name) {
        while (c != null && c != Object.class) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (Throwable ignored) {
            }
            c = c.getSuperclass();
        }
        return null;
    }

    // ------------------------------------------------------------------ 基建

    private void hook(java.lang.reflect.Executable m, XposedInterface.Hooker hooker) {
        hook(m, hooker, false);
    }

    /**
     * passthrough=true：原方法声明的受检异常原样抛给调用者（ClassLoader.loadClass
     * 的 ClassNotFoundException 语义必须保留）；false：fail-safe，hooker 异常被吞。
     */
    private void hook(java.lang.reflect.Executable m, XposedInterface.Hooker hooker,
                      boolean passthrough) {
        if (m == null) return;
        try {
            XposedInterface.HookBuilder b = super.hook(m);
            b.setExceptionMode(passthrough
                    ? XposedInterface.ExceptionMode.PASSTHROUGH
                    : XposedInterface.ExceptionMode.PROTECTIVE);
            b.intercept(hooker);
        } catch (Throwable t) {
            log("hook failed: " + m + " : " + t);
        }
    }

    private void log(String msg) {
        logStatic(msg);
        try {
            log(Log.INFO, TAG, "[" + processName + "] " + msg);
        } catch (Throwable ignored) {
        }
    }

    private static void logStatic(String msg) {
        try {
            Log.i(TAG, msg);
        } catch (Throwable ignored) {
        }
    }
}
