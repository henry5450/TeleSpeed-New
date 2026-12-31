package io.github.tehcneko.telespeed;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam;
import io.github.tehcneko.telespeed.compat.AndroidAppHelper;
import io.github.tehcneko.telespeed.compat.XC_MethodHook;
import io.github.tehcneko.telespeed.compat.XModuleResources;
import io.github.tehcneko.telespeed.compat.XSharedPreferences;
import io.github.tehcneko.telespeed.compat.XposedBridge;
import io.github.tehcneko.telespeed.compat.XposedHelpers;

/**
 * 模块入口。已迁移到 modern Xposed API（libxposed API 102）。
 *
 * <p>模块需要同时适配两类 Telegram 版本：
 * <ul>
 *   <li><b>未混淆</b>（12.10.5、13.0.3）：{@code FileLoadOperation} 及其原名字段/方法；</li>
 *   <li><b>已混淆</b>（13.2.0+）：类名 {@code h7}，方法/字段全部被 R8 重命名。</li>
 * </ul>
 * 启动时先探测 {@code FileLoadOperation} 是否存在，不存在则回退到混淆版本。
 *
 * <p>Telegram 的下载参数分两级：{@code updateParams()} 计算
 * {@code downloadChunkSizeBig} / {@code maxDownloadRequests} 等"档位字段"，再由 {@code start()}
 * 折算成真正被请求逻辑消费的 {@code currentDownloadChunkSize} / {@code currentMaxDownloadRequests}。
 * 折算只在 current 字段为 0 时发生一次，因此两条路径都要覆盖。
 */
public class SpeedHook extends XposedModule {
    private final static String TAG = "SpeedHook";
    private final static String KEY_SPEED = "speed";
    public final static String BOOST_NONE = "none";
    public final static String BOOST_AVERAGE = "average";
    public final static String BOOST_EXTREME = "extreme";
    private final static int TYPE_ERROR_SUBTITLE = 4;
    private final static long DEFAULT_MAX_FILE_SIZE = 1024L * 1024L * 2000L;

    // ---- 未混淆版本（12.10.5 / 13.0.3） ----
    private static final String CLASS_FILE_LOAD_OPERATION = "org.telegram.messenger.FileLoadOperation";
    private static final String CLASS_FILE_LOAD_OPERATION_STREAM =
            "org.telegram.messenger.FileLoadOperationStream";
    private static final String CLASS_REQUEST_INFO =
            "org.telegram.messenger.FileLoadOperation$RequestInfo";

    // ---- 混淆版本（13.2.0+）----
    // R8 每次发版都会重新分配类名和方法名，而且会把旧名字复用给别的类，所以只能按版本
    // 维护映射 + 结构校验。字段名（n/o/p/q/j0/k0/f/g/e/j/r0/b0）在各版本间保持一致，
    // 但字段宽度会变（13.4.4 的 o/p/g 从 int 变成了 byte），读写一律走 numeric 辅助方法。
    private static final class ObfProfile {
        /** 类名，默认包的类不带包前缀，例如 "w64"。 */
        final String className;
        /** updateParams 的混淆方法名。 */
        final String updateParams;
        /** start 的混淆方法名。 */
        final String start;
        /** 字段名（不同版本会被 R8 重新分配） */
        final String chunkBig;    // downloadChunkSizeBig
        final String maxReq;      // maxDownloadRequests
        final String maxReqBig;   // maxDownloadRequestsBig
        final String curChunk;    // currentDownloadChunkSize
        final String curMaxReq;   // currentMaxDownloadRequests
        final String byteBudget;  // useDownloadByteBudget
        final String connCount;   // downloadConnectionsCount
        final String forceSmall;  // forceSmallChunk
        final String totalBytes;  // totalBytesCount
        final String cdnParts;    // maxCdnParts，null 表示该版本已删除

        ObfProfile(String className, String updateParams, String start,
                   String chunkBig, String maxReq, String maxReqBig,
                   String curChunk, String curMaxReq, String byteBudget,
                   String connCount, String forceSmall, String totalBytes,
                   String cdnParts) {
            this.className = className;
            this.updateParams = updateParams;
            this.start = start;
            this.chunkBig = chunkBig;
            this.maxReq = maxReq;
            this.maxReqBig = maxReqBig;
            this.curChunk = curChunk;
            this.curMaxReq = curMaxReq;
            this.byteBudget = byteBudget;
            this.connCount = connCount;
            this.forceSmall = forceSmall;
            this.totalBytes = totalBytes;
            this.cdnParts = cdnParts;
        }
    }

    private static final ObfProfile[] OBF_PROFILES = {
            new ObfProfile("b94", "u", "r",
                    "o", "p", "q", "i0", "j0", "f", "g", "e", "a0", null),   // 13.5.0
            new ObfProfile("l74", "r", "o",
                    "n", "o", "p", "j0", "k0", "f", "g", "e", "b0", "q"),     // 13.4.6
            new ObfProfile("w64", "r", "o",
                    "n", "o", "p", "j0", "k0", "f", "g", "e", "b0", "q"),     // 13.4.4
            new ObfProfile("org.telegram.messenger.d7", "t", "q",
                    "n", "o", "p", "j0", "k0", "f", "g", "e", "b0", "q"),     // 13.3.1
            new ObfProfile("org.telegram.messenger.h7", "t", "q",
                    "n", "o", "p", "j0", "k0", "f", "g", "e", "b0", "q"),     // 13.2.0
    };

    private static final String CLASS_TL_ERROR = "org.telegram.tgnet.TLRPC$TL_error";

    /** Telegram 会员档位的下载连接数；非会员默认只有 2。必须是 2 的幂。 */
    private static final int DOWNLOAD_CONNECTIONS_COUNT = 8;

    private static long speedUpShown = 0;
    private XSharedPreferences prefs;
    private XModuleResources res;

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        // 现代 API 不允许 zygote 注入，模块初始化统一放在这里。
        // 框架接口必须在任何 hook 之前注入兼容层。
        XposedBridge.attach(this, getModuleApplicationInfo().sourceDir);

        prefs = new XSharedPreferences(BuildConfig.APPLICATION_ID, "conf");
        try {
            res = XModuleResources.createInstance(XposedBridge.modulePath(), null);
        } catch (Throwable t) {
            XposedBridge.log("模块资源加载失败，将跳过速度提升提示");
            XposedBridge.log(t);
            res = null;
        }
    }

    @Override
    public void onPackageLoaded(PackageLoadedParam param) {
        final ClassLoader classLoader = param.getDefaultClassLoader();
        if (BuildConfig.APPLICATION_ID.equals(param.getPackageName()) || !param.isFirstPackage()) {
            return;
        }
        try {
            if (classExists(CLASS_FILE_LOAD_OPERATION, classLoader)) {
                hookLegacy(classLoader);
            } else {
                ObfTarget target = findObfuscatedOperation(classLoader);
                if (target == null) {
                    throw new ClassNotFoundException("找不到 FileLoadOperation 或其混淆版本");
                }
                hookObfuscated(target, classLoader);
            }
        } catch (Throwable t) {
            XposedBridge.log(t);
            XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    String message = res != null
                            ? res.getString(R.string.unsupported)
                            : "Unsupported Telegram version.";
                    Toast.makeText((Activity) param.thisObject, "TeleSpeed: " + message, Toast.LENGTH_LONG).show();
                }
            });
        }
    }

    // ==================================================================
    // 未混淆路径（12.10.5 / 13.0.3）
    // ==================================================================

    private void hookLegacy(ClassLoader classLoader) {
        hookLegacyUpdateParams(classLoader);
        hookLegacyStart(classLoader);
        hookLegacyProcessRequestResult(classLoader);
    }

    /** 覆盖档位字段，随后被 start() 折算到 current* 字段。 */
    private void hookLegacyUpdateParams(ClassLoader classLoader) {
        XposedHelpers.findAndHookMethod(CLASS_FILE_LOAD_OPERATION, classLoader, "updateParams",
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        var speed = prefs.getString(KEY_SPEED, BOOST_AVERAGE);
                        int downloadChunkSizeBig = chunkSizeOf(speed);
                        int maxRequests = maxRequestsOf(speed);
                        var maxCdnParts = (int) (DEFAULT_MAX_FILE_SIZE / downloadChunkSizeBig);

                        XposedHelpers.setIntField(param.thisObject, "downloadChunkSizeBig", downloadChunkSizeBig);
                        XposedHelpers.setIntField(param.thisObject, "maxDownloadRequests", maxRequests);
                        XposedHelpers.setIntField(param.thisObject, "maxDownloadRequestsBig", maxRequests);
                        XposedHelpers.setIntField(param.thisObject, "maxCdnParts", maxCdnParts);
                        // 流式播放（在线看视频/听语音）走 isStream 分支，单独取用这两个字段，
                        // 不覆盖的话在线播放完全不受加速影响。
                        XposedHelpers.setIntField(param.thisObject, "downloadChunkSizeAnimation", downloadChunkSizeBig);
                        XposedHelpers.setIntField(param.thisObject, "maxDownloadRequestsAnimation", maxRequests);

                        notifyBoost(param.thisObject, XposedHelpers.getLongField(
                                param.thisObject, "totalBytesCount"), speed, classLoader);
                    }
                });
    }

    /**
     * 覆盖真正生效的 current* 字段，并处理 13.x 新增的下载预算。
     */
    private void hookLegacyStart(ClassLoader classLoader) {
        // Telegram 13.x 新增了 useDownloadByteBudget：普通文档下载时启用，
        // 非会员会被限制在 2 条连接上，同时请求带上 0x40000 标志。
        // 12.10.5 没有该字段，需要先探测。
        final boolean hasByteBudgetField = hasField(CLASS_FILE_LOAD_OPERATION, classLoader, "useDownloadByteBudget");

        XposedHelpers.findAndHookMethod(CLASS_FILE_LOAD_OPERATION, classLoader, "start",
                CLASS_FILE_LOAD_OPERATION_STREAM, long.class, boolean.class, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        Object operation = param.thisObject;
                        var speed = prefs.getString(KEY_SPEED, BOOST_AVERAGE);

                        if (hasByteBudgetField
                                && XposedHelpers.getBooleanField(operation, "useDownloadByteBudget")) {
                            // 与会员档位对齐（8 条连接）。该值参与
                            // connectionNum = requestsCount & (count - 1)，必须是 2 的幂。
                            XposedHelpers.setIntField(operation, "downloadConnectionsCount",
                                    DOWNLOAD_CONNECTIONS_COUNT);
                            // 关闭字节预算，避免请求带上 RequestFlagDownloadByteBudget(0x40000)。
                            XposedHelpers.setBooleanField(operation, "useDownloadByteBudget", false);
                        }

                        if (XposedHelpers.getBooleanField(operation, "forceSmallChunk")) {
                            // 服务器返回 LIMIT_INVALID 后 Telegram 主动把分块降到 32KB，
                            // 分块必须尊重这个纠错结果，但并发数不必跟着砍。
                            XposedHelpers.setIntField(operation, "currentMaxDownloadRequests",
                                    maxRequestsOf(speed));
                            return;
                        }

                        int chunkSize;
                        int maxRequests;
                        if (XposedHelpers.getBooleanField(operation, "isStory")) {
                            chunkSize = XposedHelpers.getIntField(operation, "downloadChunkSizeBig");
                            maxRequests = XposedHelpers.getIntField(operation, "maxDownloadRequestsBig");
                        } else if (XposedHelpers.getBooleanField(operation, "isStream")) {
                            chunkSize = XposedHelpers.getIntField(operation, "downloadChunkSizeAnimation");
                            maxRequests = XposedHelpers.getIntField(operation, "maxDownloadRequestsAnimation");
                        } else {
                            long totalBytesCount = XposedHelpers.getLongField(operation, "totalBytesCount");
                            int bigFileSizeFrom = XposedHelpers.getIntField(operation, "bigFileSizeFrom");
                            boolean big = totalBytesCount >= bigFileSizeFrom;
                            chunkSize = XposedHelpers.getIntField(operation,
                                    big ? "downloadChunkSizeBig" : "downloadChunkSize");
                            maxRequests = XposedHelpers.getIntField(operation,
                                    big ? "maxDownloadRequestsBig" : "maxDownloadRequests");
                        }

                        XposedHelpers.setIntField(operation, "currentDownloadChunkSize", chunkSize);
                        XposedHelpers.setIntField(operation, "currentMaxDownloadRequests", maxRequests);
                    }
                });
    }

    /** 抵消 LIMIT_INVALID 纠错对并发数的永久影响。 */
    private void hookLegacyProcessRequestResult(ClassLoader classLoader) {
        XposedHelpers.findAndHookMethod(CLASS_FILE_LOAD_OPERATION, classLoader, "processRequestResult",
                CLASS_REQUEST_INFO, CLASS_TL_ERROR, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        Object operation = param.thisObject;
                        if (!XposedHelpers.getBooleanField(operation, "forceSmallChunk")) {
                            return;
                        }
                        XposedHelpers.setIntField(operation, "currentMaxDownloadRequests",
                                maxRequestsOf(prefs.getString(KEY_SPEED, BOOST_AVERAGE)));
                    }
                });
    }

    // ==================================================================
    // 混淆路径（13.2.0+）
    //
    // 字段/方法对照（经 smali 逐条核对）：
    //   t()      = updateParams()
    //   q()      = start()
    //   m(g7,TL_error)Z = processRequestResult()
    //   n:I  = downloadChunkSizeBig        o:I  = maxDownloadRequests
    //   p:I  = maxDownloadRequestsBig      q:I  = maxCdnParts
    //   j0:I = currentDownloadChunkSize    k0:I = currentMaxDownloadRequests
    //   f:Z  = useDownloadByteBudget       g:I  = downloadConnectionsCount
    //   e:Z  = forceSmallChunk             j:Z  = isStory
    //   r0:Z = isStream                    b0:J = totalBytesCount
    // ==================================================================

    private void hookObfuscated(ObfTarget target, ClassLoader classLoader) {
        final String className = target.clazz.getName();
        final ObfProfile profile = target.profile;
        XposedBridge.log("TeleSpeed: 使用混淆下载类 " + className
                + " (updateParams=" + profile.updateParams + ", start=" + profile.start + ")");

        hookObfUpdateParams(className, profile.updateParams, profile, classLoader);
        hookObfStart(className, profile.start, profile, classLoader);
        hookObfProcessRequestResult(target.clazz, profile, classLoader);
    }

    /** 已确认的混淆目标。 */
    private static final class ObfTarget {
        final ObfProfile profile;
        final Class<?> clazz;

        ObfTarget(ObfProfile profile, Class<?> clazz) {
            this.profile = profile;
            this.clazz = clazz;
        }
    }

    /** updateParams：计算档位字段（方法名随版本变化，由 ObfProfile 提供）。 */
    private void hookObfUpdateParams(String className, String methodName,
                                     final ObfProfile profile, ClassLoader classLoader) {
        XposedHelpers.findAndHookMethod(className, classLoader, methodName,
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        var speed = prefs.getString(KEY_SPEED, BOOST_AVERAGE);
                        int chunkSize = chunkSizeOf(speed);
                        int maxRequests = maxRequestsOf(speed);

                        // 字段名/宽度都随版本变化（13.4.4 的 o/p 变成了 byte，13.5.0 又整体平移），
                        // 一律走 profile + numeric 辅助方法
                        XposedHelpers.setNumericField(param.thisObject, profile.chunkBig, chunkSize);
                        XposedHelpers.setNumericField(param.thisObject, profile.maxReq, maxRequests);
                        XposedHelpers.setNumericField(param.thisObject, profile.maxReqBig, maxRequests);
                        if (profile.cdnParts != null) {
                            XposedHelpers.setNumericField(param.thisObject, profile.cdnParts,
                                    (int) (DEFAULT_MAX_FILE_SIZE / chunkSize));
                        }

                        notifyBoost(param.thisObject,
                                XposedHelpers.getLongField(param.thisObject, profile.totalBytes),
                                speed, classLoader);
                    }
                });
    }

    /**
     * start()：折算 current* 字段。
     *
     * <p>混淆版只在 currentDownloadChunkSize == 0 时按分支赋值，且 isStream 分支硬编码
     * 128KB/4、普通分支里还会调用字节预算方法反推并发。这里在 before 阶段预置 current*
     * 字段，使那个 if 块整体跳过（对齐计算也用我们的分块，不会产生错位），再在 after
     * 兜底关闭预算开关。
     */
    private void hookObfStart(String className, String methodName,
                              final ObfProfile profile, ClassLoader classLoader) {
        XposedHelpers.findAndHookMethod(className, classLoader, methodName,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                        Object operation = param.thisObject;
                        if (XposedHelpers.getBooleanField(operation, profile.forceSmall)) {
                            // forceSmallChunk：让 Telegram 自己走 32KB/4 的纠错分支
                            return;
                        }
                        var speed = prefs.getString(KEY_SPEED, BOOST_AVERAGE);
                        XposedHelpers.setNumericField(operation, profile.curChunk, chunkSizeOf(speed));
                        XposedHelpers.setNumericField(operation, profile.curMaxReq, maxRequestsOf(speed));
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        Object operation = param.thisObject;
                        var speed = prefs.getString(KEY_SPEED, BOOST_AVERAGE);

                        if (XposedHelpers.getBooleanField(operation, profile.forceSmall)) {
                            // 分块保持降级，只复原并发
                            XposedHelpers.setNumericField(operation, profile.curMaxReq, maxRequestsOf(speed));
                            return;
                        }

                        if (XposedHelpers.getBooleanField(operation, profile.byteBudget)) {
                            // 关闭字节预算：请求不再带 RequestFlagDownloadByteBudget(0x40000)
                            XposedHelpers.setBooleanField(operation, profile.byteBudget, false);
                            // 与会员档位对齐（该字段可能是 byte）
                            XposedHelpers.setNumericField(operation, profile.connCount,
                                    DOWNLOAD_CONNECTIONS_COUNT);
                            // 字节预算方法可能已把 currentMaxDownloadRequests 改写成"预算/分块"的结果
                            XposedHelpers.setNumericField(operation, profile.curMaxReq,
                                    maxRequestsOf(speed));
                        }
                    }
                });
    }

    /**
     * processRequestResult()。
     *
     * <p>RequestInfo 的混淆名每个版本都会变（13.2.0 是 g7，13.3.1 是 c7，13.4.x 是 v64/k74，
     * 13.5.0 是 a94），所以这里不写字面量，直接按签名特征反射查找。
     */
    private void hookObfProcessRequestResult(Class<?> operationClass, final ObfProfile profile,
                                             ClassLoader classLoader) {
        Method target = findProcessRequestResult(operationClass);
        if (target == null) {
            XposedBridge.log("TeleSpeed: 未找到 processRequestResult 等价方法，跳过纠错恢复");
            return;
        }
        XposedHelpers.hookMethod(target, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                Object operation = param.thisObject;
                if (!XposedHelpers.getBooleanField(operation, profile.forceSmall)) {
                    return;
                }
                XposedHelpers.setNumericField(operation, profile.curMaxReq,
                        maxRequestsOf(prefs.getString(KEY_SPEED, BOOST_AVERAGE)));
            }
        });
    }

    // ==================================================================
    // 混淆类的定位
    // ==================================================================

    /**
     * 按候选名逐个尝试，并用结构特征校验。
     *
     * <p>不能仅凭"类存在"判断：R8 会复用旧名字，13.3.1 里 {@code h7} 仍然存在，
     * 但已变成另一个只有 7 个字段的小类。
     */
    private static ObfTarget findObfuscatedOperation(ClassLoader classLoader) {
        for (ObfProfile profile : OBF_PROFILES) {
            try {
                Class<?> clazz = XposedHelpers.findClass(profile.className, classLoader);
                boolean ok = isFileLoadOperation(clazz, profile);
                XposedBridge.log("TeleSpeed: 候选 " + profile.className
                        + " 字段=" + clazz.getDeclaredFields().length
                        + " 方法=" + clazz.getDeclaredMethods().length
                        + " 校验=" + (ok ? "通过" : "不符"));
                if (ok) {
                    return new ObfTarget(profile, clazz);
                }
            } catch (Throwable t) {
                XposedBridge.log("TeleSpeed: 候选 " + profile.className + " 不存在");
            }
        }
        return null;
    }

    /**
     * 结构校验：按该 profile 记录的方法名确认存在。
     * <ul>
     *   <li>无参 void 的 updateParams 与 start；</li>
     *   <li>{@code (RequestInfo, TL_error)boolean}（processRequestResult）。</li>
     * </ul>
     * 方法名在不同版本间会变，所以必须配合 profile 使用；仅靠签名无法区分多个无参方法。
     */
    private static boolean isFileLoadOperation(Class<?> clazz, ObfProfile profile) {
        return findProcessRequestResult(clazz) != null
                && hasNoArgVoid(clazz, profile.updateParams)
                && hasNoArgVoid(clazz, profile.start);
    }

    private static boolean hasNoArgVoid(Class<?> clazz, String name) {
        try {
            Method m = clazz.getDeclaredMethod(name);
            return m.getReturnType() == void.class;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    /** 找到 processRequestResult 的等价方法：两参、返回 boolean、第二个参数是 TL_error。 */
    private static Method findProcessRequestResult(Class<?> clazz) {
        for (Method m : clazz.getDeclaredMethods()) {
            if (m.getParameterCount() != 2
                    || m.getReturnType() != boolean.class
                    || !m.getParameterTypes()[1].getName().equals(CLASS_TL_ERROR)) {
                continue;
            }
            // 第一个参数是 RequestInfo（对象类型，混淆名每版不同，不做名字匹配）
            if (m.getParameterTypes()[0].isPrimitive()) {
                continue;
            }
            return m;
        }
        return null;
    }

    // ==================================================================
    // 工具方法
    // ==================================================================

    private static boolean classExists(String className, ClassLoader classLoader) {
        try {
            XposedHelpers.findClass(className, classLoader);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 探测目标类（含父类）是否存在指定字段，用于兼容不同 Telegram 版本。 */
    private static boolean hasField(String className, ClassLoader classLoader, String fieldName) {
        try {
            Class<?> clazz = XposedHelpers.findClass(className, classLoader);
            for (Class<?> current = clazz; current != null; current = current.getSuperclass()) {
                try {
                    current.getDeclaredField(fieldName);
                    return true;
                } catch (NoSuchFieldException ignored) {
                    // 继续向父类查找
                }
            }
        } catch (Throwable t) {
            XposedBridge.log("探测字段失败: " + fieldName);
            XposedBridge.log(t);
        }
        return false;
    }

    /** 档位对应的分块大小（字节）。BOOST_NONE 即 Telegram 自身的默认值。 */
    private static int chunkSizeOf(String speed) {
        if (BOOST_EXTREME.equals(speed)) {
            return 1024 * 1024;
        }
        if (BOOST_AVERAGE.equals(speed)) {
            return 1024 * 512;
        }
        return 1024 * 128;
    }

    /** 档位对应的并发请求数。BOOST_NONE 即 Telegram 自身的默认值。 */
    private static int maxRequestsOf(String speed) {
        if (BOOST_EXTREME.equals(speed)) {
            return 12;
        }
        if (BOOST_AVERAGE.equals(speed)) {
            return 8;
        }
        return 4;
    }

    /** 大文件下载时提示一次当前档位，五分钟内不重复。 */
    private void notifyBoost(Object operation, long fileSize, String speed, ClassLoader classLoader) {
        if (BOOST_NONE.equals(speed) || res == null) {
            return;
        }
        try {
            if (fileSize <= 15 * 1024 * 1024
                    || System.currentTimeMillis() - speedUpShown <= 1000 * 60 * 5) {
                return;
            }
            speedUpShown = System.currentTimeMillis();

            String speedString;
            if (BOOST_AVERAGE.equals(speed)) {
                speedString = res.getString(R.string.boost_average);
            } else if (BOOST_EXTREME.equals(speed)) {
                speedString = res.getString(R.string.boost_extreme);
            } else {
                speedString = res.getString(R.string.boost_none);
            }
            var title = res.getString(R.string.speed_toast);
            var subtitle = res.getString(R.string.speed_toast_level, "Nekogram", speedString);
            try {
                var notificationCenterClass = XposedHelpers.findClass(
                        "org.telegram.messenger.NotificationCenter", classLoader);
                var globalInstance = XposedHelpers.callStaticMethod(notificationCenterClass, "getGlobalInstance");
                new Handler(Looper.getMainLooper()).post(() -> XposedHelpers.callMethod(
                        globalInstance,
                        "postNotificationName",
                        XposedHelpers.getStaticIntField(notificationCenterClass, "showBulletin"),
                        new Object[]{
                                TYPE_ERROR_SUBTITLE,
                                title,
                                subtitle}));
            } catch (Throwable t) {
                XposedBridge.log(t);
                Toast.makeText(AndroidAppHelper.currentApplication(), title + "\n" + subtitle, Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }
}
