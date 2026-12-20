package com.zgcwkj.xpmibackup.hook;

import android.app.ActivityManager;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.text.format.DateFormat;
import android.widget.Toast;
import com.zgcwkj.comm.ConfigHelp;
import com.zgcwkj.comm.LogHelp;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;

/**
 * 小米备份的 NAS 自动备份入口与定时调度
 *
 * 调度职责说明：
 * 原生 com.miui.backup.auto.AutoBackupService 里有两套调度，JobId 101 是本地自动备份，
 * JobId 103 是 NAS 自动备份。原生 NAS 分支用 SysUtils.a() 算触发时间，
 * 而该方法的换算方式算出来的触发时间是不可用的，
 * 所以 NAS 定时备份由本模块自己按"选中星期 + 时分"计算并调度 JobId 103。
 *
 * 调度约束：
 * 1. Job 必须打上原生 JobSchedulerTagHelper 的三个 extras（job_tag/job_type/job_time），
 *    原生 NASBackupProvider 用 job_time + minLatency 反查下次备份时间，缺了 extras 查不到
 * 2. Job 一触发就先排下一次，再判断本轮有没有真的拉起备份，避免进程被杀导致后续调度丢失
 * 3. 备份没有真正启动时按固定间隔重试，次数用完就等下一个计划日，避免整天跳过
 * 4. 开关、日期、时间、备份项目任意一项变化都要重排
 *
 * 界面说明：
 * NAS 自动备份没有独立页面。日期和时间直接沿用原生「自动备份」里的设置（同一组偏好键），
 * 备份项目点进去就是原生的选择页 AutoBackupChooseActivity，模块不另写 UI，
 * 只把原生选中的应用镜像到 NAS 的项目键 pref_nas_auto_backup_pkgfeatures。
 */
public class AutoBackupHook {
    private static final String TAG = "XpMiBackup";
    private static final String STATION_PACKAGE = "com.xiaomi.station";
    private static final String STATION_SWITCH_URI = "content://com.xiaomi.station.settingsprovider/switch";
    private static final String AUTO_BACKUP_SERVICE_CLASS = "com.miui.backup.auto.AutoBackupService";
    private static final String NAS_TRANSFER_SERVICE_CLASS = "com.miui.backup.nas.NASTransferService";
    private static final String NAS_HOME_ACTIVITY_CLASS = "com.miui.backup.nas.NASHomeActivity";
    private static final String DIST_CLIENT_SERVICE_CLASS = "com.miui.backup.dfs.DistFileClientService";
    private static final String AUTO_BACKUP_CHOOSE_ACTIVITY = "com.miui.backup.settings.AutoBackupChooseActivity";
    private static final String PREF_NAME_SUFFIX = "_preferences";

    /**
     * 原生偏好键，不能被改名：更多设置页、自动备份服务都直接读这些键
     */
    private static final String PREF_KEY_DATE = "local_auto_backup_date";
    private static final String PREF_KEY_TIME = "local_auto_backup_time";
    private static final String PREF_KEY_HOUR = "local_auto_backup_time_hour";
    private static final String PREF_KEY_MINUTE = "local_auto_backup_time_minute";
    private static final String PREF_KEY_NAS_TASK = "pref_nas_auto_backup_task";
    private static final String PREF_KEY_NAS_DEVICE_ID = "pref_nas_auto_backup_device_id";
    private static final String PREF_KEY_NAS_DEVICE_NAME = "pref_nas_auto_backup_device_name";
    private static final String PREF_KEY_NAS_PACKAGES = "pref_nas_auto_backup_pkgfeatures";
    /**
     * 原生 NASTransferService 的运行标记，服务在跑时为 true，与备份项目无关
     */
    private static final String PREF_NAME_NAS_SERVICE = "com.miui.backup.service.NASTransferService_preferences";
    private static final String PREF_KEY_NAS_SERVICE_WORKING = "pref_key_isworking";
    /**
     * 原生自动备份项目：按用户 0/1 各存一份 "包名 特性"，另有"全部用户应用"开关
     */
    private static final String PREF_KEY_LOCAL_PACKAGES_PREFIX = "pref_auto_backup_pkgfeatures";
    private static final String PREF_KEY_LOCAL_ALL_USER_APP = "local_auto_backup_all_user_app";

    /**
     * 模块自己使用的键，只存调度状态，不参与原生读取
     */
    private static final String KEY_NAS_AUTO_BACKUP = "xpmibackup_nas_auto_backup";
    private static final String KEY_NAS_AUTO_BACKUP_ITEMS = "xpmibackup_nas_auto_backup_items";
    private static final String KEY_NAS_AUTO_BACKUP_DATE = "xpmibackup_nas_auto_backup_date";
    private static final String KEY_NAS_AUTO_BACKUP_TIME = "xpmibackup_nas_auto_backup_time";
    private static final String KEY_NAS_AUTO_BACKUP_NEXT = "xpmibackup_nas_auto_backup_next";
    private static final String KEY_NAS_AUTO_BACKUP_RETRY = "xpmibackup_nas_auto_backup_retry";

    private static final int NAS_AUTO_BACKUP_DAYS_ALL = 127;
    private static final int NAS_AUTO_BACKUP_HOUR = 2;
    private static final int NAS_AUTO_BACKUP_MINUTE = 30;
    private static final int NAS_AUTO_BACKUP_JOB_ID = 103;
    /**
     * 打开原生项目选择页的请求码，避开原生自己用的请求码
     */
    private static final int REQUEST_CHOOSE_ITEMS = 3;
    /**
     * 锁屏密码确认请求码，避开原生自己用的请求码
     */
    private static final int REQUEST_CONFIRM_PASSWORD = 4;

    /**
     * 与原生 JobSchedulerTagHelper 保持一致的 extras
     */
    private static final String JOB_EXTRA_TAG = "job_tag";
    private static final String JOB_EXTRA_TYPE = "job_type";
    private static final String JOB_EXTRA_TIME = "job_time";
    private static final String JOB_TAG_NAS = "nas_auto_backup";
    private static final String JOB_TYPE_NAS = "nas_backup";

    private static final long SCHEDULE_REFRESH_DELAY_MS = 500L;
    /**
     * Job 触发后等待 NAS 备份服务起来的时间，超过这个时间还没起来就按失败重试
     */
    private static final long VERIFY_DELAY_MS = 90_000L;
    private static final long RETRY_DELAY_MS = 15 * 60_000L;
    /**
     * 自动备份拉起的 NAS 备份服务被认为仍在运行的时间窗
     */
    private static final long BACKUP_RUNNING_WINDOW_MS = 10 * 60_000L;
    private static final int MAX_RETRY_COUNT = 3;

    private static final int[] DAY_MAP = {Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY, Calendar.THURSDAY, Calendar.FRIDAY, Calendar.SATURDAY, Calendar.SUNDAY};
    private static final String[] DAY_KEYS_ZH = {"周一", "周二", "周三", "周四", "周五", "周六", "周日"};
    private static final String[] DAY_KEYS_EN = {"Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"};

    private static WeakReference<Object> nasSwitchPreferenceRef = new WeakReference<>(null);
    private static WeakReference<Object> nasDatePreferenceRef = new WeakReference<>(null);
    private static WeakReference<Object> nasTimePreferenceRef = new WeakReference<>(null);
    private static WeakReference<Object> nasItemsPreferenceRef = new WeakReference<>(null);
    private static Context appContext;
    private static boolean sharedPreferencesHooked;
    /**
     * 模块自己写原生偏好时置位，避免把自己的写入当成用户改动再触发一次重排
     * 必须在 edit()/putXxx()/apply() 全程持有，putXxx 才是 hook 命中的时机
     */
    private static final ThreadLocal<Boolean> INTERNAL_WRITE = new ThreadLocal<>();
    /**
     * 定时任务触发时间点，用于判断本轮有没有真的拉起 NAS 备份
     */
    private static volatile long triggerWindowStart;
    /**
     * NAS 备份服务的最近一次启动时间，由 NASTransferService.onStartCommand 记录
     */
    private static volatile long lastNasTransferStart;
    private static boolean processMismatchWarned;
    private static boolean connectTypeLookupWarned;

    /**
     * 安装 NAS 自动备份相关 Hook
     */
    public void hook(XC_LoadPackage.LoadPackageParam lpparam) {
        hookSchedulePreferenceWrites();
        hookStationGates(lpparam);
        hookNasTransferStart(lpparam);
        hookNasHomeWorkingCheck(lpparam);
        hookMoreSettingsNasAutoBackup(lpparam);
        hookNasAutoBackupJobLifecycle(lpparam);
    }

    // ---------------------------------------------------------------- 偏好监听

    /**
     * 监听会影响调度的原生偏好写入，写入后延迟重排
     * 日期和时间由原生控件写入，NAS 开关、备份项目由原生 NAS 页面或模块写入
     */
    private static synchronized void hookSchedulePreferenceWrites() {
        if (sharedPreferencesHooked) {
            return;
        }
        try {
            var editorClass = Class.forName("android.app.SharedPreferencesImpl$EditorImpl");
            hookEditorWrite(editorClass, "putInt", "putInt", String.class, int.class);
            hookEditorWrite(editorClass, "putBoolean", "putBoolean", String.class, boolean.class);
            hookEditorWrite(editorClass, "remove", "remove", String.class);
            hookEditorWrite(editorClass, "putStringSet", "putStringSet", String.class, java.util.Set.class);
            sharedPreferencesHooked = true;
            LogHelp.i(TAG, "AutoBackupHook: schedule preference writes hooked");
        } catch (Throwable e) {
            logError("AutoBackupHook: hook schedule preference writes failed", e);
        }
    }

    /**
     * 挂单个 EditorImpl 写入方法，只对参与调度的键做延迟重排
     */
    private static void hookEditorWrite(Class<?> editorClass, String methodName, String source, Class<?>... parameterTypes) {
        try {
            var typesAndCallback = new Object[parameterTypes.length + 1];
            System.arraycopy(parameterTypes, 0, typesAndCallback, 0, parameterTypes.length);
            typesAndCallback[parameterTypes.length] = new XC_MethodHook() {
                /**
                 * 偏好写入后延迟重排，等待原生控件写完同组键
                 */
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (isInternalWrite()) {
                        return;
                    }
                    var key = (String) param.args[0];
                    if (!isSchedulePreferenceKey(key)) {
                        return;
                    }
                    ensureAppContext();
                    if (appContext == null) {
                        return;
                    }
                    // 项目键要等原生 apply 落盘后再读，否则读到的是旧值
                    requestScheduleRefresh(source, isLocalItemsKey(key));
                }
            };
            XposedHelpers.findAndHookMethod(editorClass, methodName, typesAndCallback);
        } catch (Throwable e) {
            logError("AutoBackupHook: hook editor " + methodName + " failed", e);
        }
    }

    /**
     * 当前线程是否处在模块自己写原生偏好的过程中
     */
    private static boolean isInternalWrite() {
        return Boolean.TRUE.equals(INTERNAL_WRITE.get());
    }

    /**
     * 判断偏好键是否参与调度计算：日期、时间、NAS 开关、NAS 项目、原生的自动备份项目
     */
    private static boolean isSchedulePreferenceKey(String key) {
        return PREF_KEY_DATE.equals(key) || PREF_KEY_HOUR.equals(key) || PREF_KEY_MINUTE.equals(key)
            || PREF_KEY_NAS_TASK.equals(key) || PREF_KEY_NAS_PACKAGES.equals(key) || isLocalItemsKey(key);
    }

    /**
     * 判断是不是原生「自动备份」的项目键
     */
    private static boolean isLocalItemsKey(String key) {
        if (key == null) {
            return false;
        }
        return PREF_KEY_LOCAL_ALL_USER_APP.equals(key) || key.startsWith(PREF_KEY_LOCAL_PACKAGES_PREFIX);
    }

    /**
     * 模块还没拿到应用上下文时，从当前进程的 Application 补一个
     * SharedPreferencesImpl$EditorImpl 只有 mEditorLock/mModified/mClear，没有 context 字段，
     * 想从编辑器里取上下文拿不到，只能问 ActivityThread
     */
    private static void ensureAppContext() {
        if (appContext != null) {
            return;
        }
        try {
            var application = XposedHelpers.callStaticMethod(Class.forName("android.app.ActivityThread"), "currentApplication");
            if (application instanceof Context) {
                saveAppContext((Context) application);
            }
        } catch (Throwable ignored) {
            // 取不到就等 Job 或设置页提供上下文
        }
    }

    /**
     * 延迟重排，等待原生控件完成整组偏好写入
     * syncItems 为 true 时先把原生自动备份项目镜像成 NAS 项目，再重排
     */
    private static void requestScheduleRefresh(String source, boolean syncItems) {
        var context = appContext;
        if (context == null) {
            return;
        }
        LogHelp.i(TAG, "AutoBackupHook: schedule preference changed by " + source);
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try {
                if (syncItems) {
                    mirrorLocalItemsToNas(context);
                }
                syncNasAutoBackupSchedule(context);
                refreshNasAutoBackupPreferenceViews(context);
            } catch (Throwable e) {
                logError("AutoBackupHook: delayed refresh NAS auto backup schedule failed", e);
            }
        }, SCHEDULE_REFRESH_DELAY_MS);
    }

    // ---------------------------------------------------------------- 原生条件放行

    /**
     * 放开 NAS 自动备份依赖的智能存储开关和包存在性检查
     */
    private void hookStationGates(XC_LoadPackage.LoadPackageParam lpparam) {
        hookStationSwitchQueryBundle();
        hookStationSwitchQuery();
        hookStationPackageCheck(lpparam);
    }

    /**
     * 拦截新版 ContentResolver 查询智能存储开关，返回已开启状态
     */
    private void hookStationSwitchQueryBundle() {
        try {
            XposedHelpers.findAndHookMethod(android.content.ContentResolver.class, "query",
                Uri.class, String[].class, Bundle.class, CancellationSignal.class,
                new XC_MethodHook() {
                    /**
                     * 命中智能存储开关 URI 时，返回带 switch_on=true 的空游标
                     */
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        setStationSwitchResult(param, (Uri) param.args[0]);
                    }
                });
        } catch (Throwable e) {
            logError("AutoBackupHook: hook bundle station switch query failed", e);
        }
    }

    /**
     * 拦截 ContentResolver 查询智能存储开关，返回已开启状态
     */
    private void hookStationSwitchQuery() {
        try {
            XposedHelpers.findAndHookMethod(android.content.ContentResolver.class, "query",
                Uri.class, String[].class, String.class, String[].class, String.class,
                new XC_MethodHook() {
                    /**
                     * 命中智能存储开关 URI 时，返回带 switch_on=true 的空游标
                     */
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        setStationSwitchResult(param, (Uri) param.args[0]);
                    }
                });
        } catch (Throwable e) {
            logError("AutoBackupHook: hook legacy station switch query failed", e);
        }
    }

    /**
     * 为智能存储开关查询构造统一的返回游标
     */
    private static void setStationSwitchResult(XC_MethodHook.MethodHookParam param, Uri uri) {
        if (uri == null || !STATION_SWITCH_URI.equals(uri.toString())) {
            return;
        }
        var cursor = new MatrixCursor(new String[]{"switch_on"});
        var extras = new Bundle();
        extras.putBoolean("switch_on", true);
        cursor.setExtras(extras);
        param.setResult(cursor);
    }

    /**
     * 让 NAS 自动备份执行前的 com.xiaomi.station 安装检查通过
     * 原生用 PackageManager.getPackageInfo 判断安装，模块在框架层只对这个包名放行
     * PackageManager是抽象类，实际调用的是实现类的重写方法，所以要挂在实现类上
     */
    private void hookStationPackageCheck(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            var clazz = XposedHelpers.findClassIfExists("android.app.ApplicationPackageManager", lpparam.classLoader);
            if (clazz == null) {
                LogHelp.w(TAG, "AutoBackupHook: ApplicationPackageManager not found, station check stays native");
                return;
            }
            var hooked = XposedBridge.hookAllMethods(clazz, "getPackageInfo", new XC_MethodHook() {
                /**
                 * 仅放行智能存储包名，其它包的存在性检查保持原逻辑
                 */
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args.length >= 1 && STATION_PACKAGE.equals(param.args[0])) {
                        param.setResult(new PackageInfo());
                    }
                }
            });
            if (hooked.isEmpty()) {
                LogHelp.w(TAG, "AutoBackupHook: PackageManager.getPackageInfo not found, station check stays native");
            }
        } catch (Throwable e) {
            logError("AutoBackupHook: hook station package check failed", e);
        }
    }

    // ---------------------------------------------------------------- Job 生命周期

    /**
     * 记录 NAS 备份服务真实启动的时间点，用于判断某次定时任务有没有拉起备份
     */
    private void hookNasTransferStart(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            var clazz = XposedHelpers.findClass(NAS_TRANSFER_SERVICE_CLASS, lpparam.classLoader);
            var startMethod = getDeclaredServiceMethod(clazz, "onStartCommand", android.content.Intent.class, int.class, int.class);
            if (startMethod != null) {
                XposedBridge.hookMethod(startMethod, new XC_MethodHook() {
                    /**
                     * 备份服务启动即记录时间，短时间跑完也不会被误判成没启动
                     */
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        lastNasTransferStart = System.currentTimeMillis();
                        saveAppContext((Context) param.thisObject);
                    }
                });
            }
            var unbindMethod = getDeclaredServiceMethod(clazz, "onUnbind", android.content.Intent.class);
            if (unbindMethod != null) {
                XposedBridge.hookMethod(unbindMethod, new XC_MethodHook() {
                    /**
                     * 自动备份触发时 JobService 在 onStartJob 返回后立刻被销毁并解绑本服务，
                     * 原生此时还没把 pref_key_isworking 置 true，onUnbind 会直接 stopSelf 把备份掐断，
                     * 这里在原生检查前先置位，让服务活到备份跑完
                     */
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            if (!isAutoBackupTransferRunning() || !(param.thisObject instanceof Context)) {
                                return;
                            }
                            if (!setNasTransferWorking((Context) param.thisObject, true)) {
                                return;
                            }
                            LogHelp.i(TAG, "AutoBackupHook: keep NAS transfer service alive after unbind");
                        } catch (Throwable e) {
                            logError("AutoBackupHook: keep NAS transfer service alive failed", e);
                        }
                    }
                });
            }
            var destroyMethod = getDeclaredServiceMethod(clazz, "onDestroy");
            if (destroyMethod != null) {
                XposedBridge.hookMethod(destroyMethod, new XC_MethodHook() {
                    /**
                     * 服务销毁时原生若没走终态，会把上面写入的运行标记留在偏好里，
                     * 残留的 true 会让手动进 NAS 备份页被当成"备份中"直接跳过密码校验
                     */
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (!(param.thisObject instanceof Context)) {
                                return;
                            }
                            var context = (Context) param.thisObject;
                            var prefs = context.getSharedPreferences(PREF_NAME_NAS_SERVICE, Context.MODE_PRIVATE);
                            if (!prefs.getBoolean(PREF_KEY_NAS_SERVICE_WORKING, false)) {
                                return;
                            }
                            if (setNasTransferWorking(context, false)) {
                                LogHelp.w(TAG, "AutoBackupHook: NAS service working preference cleared on destroy");
                            }
                        } catch (Throwable e) {
                            logError("AutoBackupHook: clear NAS working preference on destroy failed", e);
                        }
                    }
                });
            }
        } catch (Throwable e) {
            logError("AutoBackupHook: hook NAS transfer start failed", e);
        }
    }

    /**
     * 只取目标类自己声明的方法，避免子类未覆写时误挂到 Service 基类影响其它服务
     */
    private static java.lang.reflect.Method getDeclaredServiceMethod(Class<?> clazz, String name, Class<?>... params) {
        try {
            return clazz.getDeclaredMethod(name, params);
        } catch (NoSuchMethodException e) {
            LogHelp.w(TAG, "AutoBackupHook: " + clazz.getSimpleName() + "." + name + " not declared, hook skipped");
            return null;
        }
    }

    /**
     * 写原生"NAS 服务正在运行"标记，直接写它所在的偏好文件
     * 原生同签名的写入口有多个且名字随版本变化，这里不再按名字找方法
     */
    private static boolean setNasTransferWorking(Context context, boolean working) {
        try {
            var prefs = context.getSharedPreferences(PREF_NAME_NAS_SERVICE, Context.MODE_PRIVATE);
            // 原生紧接着就会读这个标记，必须同步落盘
            if (prefs.edit().putBoolean(PREF_KEY_NAS_SERVICE_WORKING, working).commit()) {
                return true;
            }
            LogHelp.w(TAG, "AutoBackupHook: set NAS service working preference commit failed");
        } catch (Throwable e) {
            logError("AutoBackupHook: set NAS service working preference failed", e);
        }
        return false;
    }

    /**
     * 进入 NAS 备份页时先清掉残留的运行标记，并把残留的自动备份连接类型复位成手动
     * 原生看到运行标记为 true 会直接跳进度页，连接类型还是自动时会整段跳过锁屏密码校验
     */
    private void hookNasHomeWorkingCheck(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            var clazz = XposedHelpers.findClassIfExists(NAS_HOME_ACTIVITY_CLASS, lpparam.classLoader);
            if (clazz == null) {
                return;
            }
            var hook = new XC_MethodHook() {
                /**
                 * 原生判断是否在备份中之前清残留，真正在跑的备份不会被误清
                 */
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (!(param.thisObject instanceof Context)) {
                            return;
                        }
                        clearStaleNasWorkingPreference((Context) param.thisObject);
                        resetAutoConnectTypeIfIdle((Context) param.thisObject);
                    } catch (Throwable e) {
                        logError("AutoBackupHook: prepare NAS home state failed", e);
                    }
                }
            };
            var method = XposedHelpers.findMethodExactIfExists(clazz, "onCreate", Bundle.class);
            if (method == null) {
                LogHelp.w(TAG, "AutoBackupHook: NAS home onCreate not found, stale working check inactive");
                return;
            }
            // onCreate是公开回调名，原生在里面判断是否切到进度页，不依赖混淆方法名
            XposedBridge.hookMethod(method, hook);
        } catch (Throwable e) {
            logError("AutoBackupHook: hook NAS home working check failed", e);
        }
    }

    /**
     * Job 触发后立刻排下一次，再校验本轮备份是否真的起来，没起来则安排短周期重试
     * 原生 onStartJob 只有 101（本地）和 103（NAS）两个 id，必须按 id 区分
     */
    private void hookNasAutoBackupJobLifecycle(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            var clazz = XposedHelpers.findClass(AUTO_BACKUP_SERVICE_CLASS, lpparam.classLoader);
            XposedHelpers.findAndHookMethod(clazz, "onStartJob", JobParameters.class, new XC_MethodHook() {
                /**
                 * 原生 checkPreStartAutoBackupService 之前清掉上次异常中断残留的运行标记，
                 * 否则原生会直接取消本轮 Job 并把备份日期改成周一
                 */
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        var context = (Context) param.thisObject;
                        if (context == null || getJobId(param.args[0]) != NAS_AUTO_BACKUP_JOB_ID) {
                            return;
                        }
                        clearStaleNasWorkingPreference(context);
                    } catch (Throwable e) {
                        logError("AutoBackupHook: clear stale NAS working preference failed", e);
                    }
                }

                /**
                 * 原生 onStartJob 返回后重排下一次，并延迟校验本轮是否真的拉起备份
                 */
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        var context = (Context) param.thisObject;
                        if (context == null) {
                            return;
                        }
                        saveAppContext(context);
                        warnIfNasServiceProcessMismatch(context);
                        var jobId = getJobId(param.args[0]);
                        if (jobId != NAS_AUTO_BACKUP_JOB_ID) {
                            return;
                        }
                        if (!isNasAutoBackupEnabled(context)) {
                            LogHelp.i(TAG, "AutoBackupHook: NAS auto backup disabled at job start, cancel job");
                            cancelNasAutoBackupJob(context);
                            clearNextTrigger(context);
                            return;
                        }
                        triggerWindowStart = System.currentTimeMillis();
                        // 先排下一次，避免备份途中进程被杀导致后续调度丢失
                        scheduleNextOccurrence(context);
                        LogHelp.i(TAG, "AutoBackupHook: NAS auto backup job fired, verify in "
                            + (VERIFY_DELAY_MS / 1000) + "s");
                        new Handler(Looper.getMainLooper()).postDelayed(
                            () -> verifyJobStarted(context), VERIFY_DELAY_MS);
                    } catch (Throwable e) {
                        logError("AutoBackupHook: handle NAS auto backup job start failed", e);
                    }
                }
            });
        } catch (Throwable e) {
            logError("AutoBackupHook: hook NAS auto backup job failed", e);
        }
    }

    /**
     * 读取 JobParameters 的 jobId，取不到时返回 -1
     */
    private static int getJobId(Object jobParameters) {
        if (jobParameters == null) {
            return -1;
        }
        try {
            return (int) XposedHelpers.callMethod(jobParameters, "getJobId");
        } catch (Throwable e) {
            logError("AutoBackupHook: read jobId failed", e);
            return -1;
        }
    }

    /**
     * 校验本轮定时任务是否真的拉起了 NAS 备份，没拉起则重试，重试用完就等下一个计划日
     */
    private static void verifyJobStarted(Context context) {
        try {
            if (!isNasAutoBackupEnabled(context)) {
                cancelNasAutoBackupJob(context);
                return;
            }
            if (didNasBackupStart()) {
                LogHelp.i(TAG, "AutoBackupHook: NAS auto backup started, next at " + formatTime(getNextTrigger(context)));
                resetRetryCount(context);
                return;
            }
            var retry = getRetryCount(context) + 1;
            if (retry <= MAX_RETRY_COUNT) {
                setRetryCount(context, retry);
                var triggerAt = System.currentTimeMillis() + RETRY_DELAY_MS;
                LogHelp.w(TAG, "AutoBackupHook: NAS auto backup did not start, retry "
                    + retry + "/" + MAX_RETRY_COUNT + " at " + formatTime(triggerAt));
                scheduleNasJob(context, triggerAt);
                return;
            }
            LogHelp.w(TAG, "AutoBackupHook: NAS auto backup retry exhausted, wait next plan at "
                + formatTime(getNextTrigger(context)));
            resetRetryCount(context);
        } catch (Throwable e) {
            logError("AutoBackupHook: verify NAS auto backup job failed", e);
        } finally {
            // 校验结束即关闭本轮触发窗口，避免之后的手动备份被当成自动备份
            triggerWindowStart = 0;
        }
    }

    /**
     * 定时状态是进程内静态变量，若两个服务配置在不同进程会互相看不到，这里提示一次
     */
    private static void warnIfNasServiceProcessMismatch(Context context) {
        if (processMismatchWarned) {
            return;
        }
        try {
            var autoProcess = getServiceProcessName(context, AUTO_BACKUP_SERVICE_CLASS);
            var nasProcess = getServiceProcessName(context, NAS_TRANSFER_SERVICE_CLASS);
            if (autoProcess.equals(nasProcess)) {
                return;
            }
            processMismatchWarned = true;
            LogHelp.w(TAG, "AutoBackupHook: AutoBackupService process " + autoProcess
                + " differs from NASTransferService process " + nasProcess
                + ", in-process start detection may fail");
        } catch (Throwable e) {
            logError("AutoBackupHook: read service process failed", e);
        }
    }

    /**
     * 读取服务声明的进程名，默认与包名相同
     */
    private static String getServiceProcessName(Context context, String className) {
        try {
            var info = context.getPackageManager().getServiceInfo(
                new ComponentName(context.getPackageName(), className), 0);
            return info.processName == null || info.processName.isEmpty() ? context.getPackageName() : info.processName;
        } catch (Throwable e) {
            return context.getPackageName();
        }
    }

    /**
     * 本轮触发窗口内 NAS 备份服务有没有启动过
     */
    private static boolean didNasBackupStart() {
        var windowStart = triggerWindowStart;
        if (windowStart <= 0) {
            return false;
        }
        return lastNasTransferStart >= windowStart;
    }

    /**
     * 本轮自动备份拉起的 NAS 备份服务是否还在运行时间窗内
     */
    private static boolean isAutoBackupTransferRunning() {
        var windowStart = triggerWindowStart;
        var start = lastNasTransferStart;
        if (windowStart <= 0 || start < windowStart) {
            return false;
        }
        return System.currentTimeMillis() - start < BACKUP_RUNNING_WINDOW_MS;
    }

    /**
     * 清理上次被异常中断残留的"NAS 服务正在运行"标记
     * 原生 checkPreStartAutoBackupService 读到该标记为 true 会取消本轮 Job 并把备份日期改成周一
     */
    private static void clearStaleNasWorkingPreference(Context context) {
        var prefs = context.getSharedPreferences(PREF_NAME_NAS_SERVICE, Context.MODE_PRIVATE);
        if (!prefs.getBoolean(PREF_KEY_NAS_SERVICE_WORKING, false)
            || isNasTransferRecentlyStarted() || isNasTransferServiceRunning(context)) {
            return;
        }
        if (setNasTransferWorking(context, false)) {
            LogHelp.w(TAG, "AutoBackupHook: stale NAS service working preference cleared");
        }
    }

    /**
     * NAS 备份服务是否真的在运行，跨进程也能判断，避免把正在跑的备份误判成残留
     */
    private static boolean isNasTransferServiceRunning(Context context) {
        try {
            var manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (manager == null) {
                return false;
            }
            var services = manager.getRunningServices(500);
            if (services == null) {
                return false;
            }
            for (var service : services) {
                var component = service.service;
                if (component != null && context.getPackageName().equals(component.getPackageName())
                    && NAS_TRANSFER_SERVICE_CLASS.equals(component.getClassName())) {
                    return true;
                }
            }
        } catch (Throwable e) {
            logError("AutoBackupHook: check NAS transfer service running failed", e);
        }
        return false;
    }

    /**
     * 手动进入 NAS 页且没有 NAS 传输服务在跑时，把原生残留的自动备份连接类型复位成手动
     * 原生连接类型还是自动时会整段跳过锁屏密码校验
     */
    private static void resetAutoConnectTypeIfIdle(Context context) {
        // 自动备份跑着时这个字段决定备份目录和通知类型，不能动；只看本轮自动备份和服务是否都在空闲
        if (isNasTransferServiceRunning(context) || isAutoBackupTransferRunning()) {
            return;
        }
        try {
            var clazz = XposedHelpers.findClassIfExists(DIST_CLIENT_SERVICE_CLASS, context.getClassLoader());
            if (clazz == null) {
                return;
            }
            var service = findDistClientService(clazz);
            if (service == null) {
                return;
            }
            var typeField = findConnectTypeField(clazz);
            if (typeField == null) {
                return;
            }
            typeField.setAccessible(true);
            if (typeField.getInt(service) == 0) {
                return;
            }
            typeField.setInt(service, 0);
            LogHelp.i(TAG, "AutoBackupHook: NAS connect type reset to manual before NAS home");
        } catch (Throwable e) {
            logError("AutoBackupHook: reset NAS connect type failed", e);
        }
    }

    /**
     * 取 DFS 客户端服务的单例，按静态无参且返回自身的唯一方法定位
     */
    private static Object findDistClientService(Class<?> clazz) throws Exception {
        var candidates = new ArrayList<Method>();
        for (var method : clazz.getDeclaredMethods()) {
            if (Modifier.isStatic(method.getModifiers())
                && method.getParameterCount() == 0
                && method.getReturnType() == clazz) {
                candidates.add(method);
            }
        }
        // 出现多个候选就放弃，不猜是哪一个
        if (candidates.size() != 1) {
            warnConnectTypeLookup("singleton method is not unique");
            return null;
        }
        var method = candidates.get(0);
        method.setAccessible(true);
        return method.invoke(null);
    }

    /**
     * 取 DFS 客户端服务里唯一的整型字段作为连接类型
     */
    private static Field findConnectTypeField(Class<?> clazz) {
        var candidates = new ArrayList<Field>();
        for (var field : clazz.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers()) && field.getType() == int.class) {
                candidates.add(field);
            }
        }
        if (candidates.size() != 1) {
            warnConnectTypeLookup("connect type field is not unique");
            return null;
        }
        return candidates.get(0);
    }

    /**
     * 连接类型反射定位失败时只提示一次
     */
    private static void warnConnectTypeLookup(String reason) {
        if (connectTypeLookupWarned) {
            return;
        }
        connectTypeLookupWarned = true;
        LogHelp.w(TAG, "AutoBackupHook: " + reason + ", NAS connect type stays native");
    }

    /**
     * 本次进程里 NAS 备份服务是否在运行时间窗内启动过
     */
    private static boolean isNasTransferRecentlyStarted() {
        var start = lastNasTransferStart;
        return start > 0 && System.currentTimeMillis() - start < BACKUP_RUNNING_WINDOW_MS;
    }

    // ---------------------------------------------------------------- 调度核心

    /**
     * 按当前配置重排 NAS 自动备份：开关、备份项目、星期、时间任意一项变化都会走到这里
     */
    private static void syncNasAutoBackupSchedule(Context context) {
        if (!isNasAutoBackupEnabled(context)) {
            LogHelp.i(TAG, "AutoBackupHook: NAS auto backup disabled, cancel job");
            resetRetryCount(context);
            cancelNasAutoBackupJob(context);
            clearNextTrigger(context);
            return;
        }
        if (getNasBackupPackages(context).isEmpty()) {
            LogHelp.w(TAG, "AutoBackupHook: NAS auto backup items is empty, cancel job");
            resetRetryCount(context);
            cancelNasAutoBackupJob(context);
            clearNextTrigger(context);
            return;
        }
        resetRetryCount(context);
        scheduleNextOccurrence(context);
    }

    /**
     * 按"选中星期 + 时分"排下一次
     */
    private static void scheduleNextOccurrence(Context context) {
        var triggerAt = computeNextTriggerMillis(getAutoBackupDate(context), getAutoBackupHour(context), getAutoBackupMinute(context));
        if (triggerAt <= 0) {
            LogHelp.w(TAG, "AutoBackupHook: no selected backup day, cancel job");
            cancelNasAutoBackupJob(context);
            clearNextTrigger(context);
            return;
        }
        scheduleNasJob(context, triggerAt);
    }

    /**
     * 调度原生 AutoBackupService 的 NAS Job，并补齐原生查询下次时间所需的 extras
     */
    private static void scheduleNasJob(Context context, long triggerAt) {
        cancelNasAutoBackupJob(context);
        var scheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (scheduler == null) {
            LogHelp.e(TAG, "AutoBackupHook: JobScheduler is null, skip schedule", null);
            return;
        }
        var delay = Math.max(0L, triggerAt - System.currentTimeMillis());
        var extras = new PersistableBundle();
        extras.putString(JOB_EXTRA_TAG, JOB_TAG_NAS);
        extras.putString(JOB_EXTRA_TYPE, JOB_TYPE_NAS);
        extras.putLong(JOB_EXTRA_TIME, System.currentTimeMillis());
        var component = new ComponentName(context.getPackageName(), AUTO_BACKUP_SERVICE_CLASS);
        var builder = new JobInfo.Builder(NAS_AUTO_BACKUP_JOB_ID, component)
            .setMinimumLatency(delay)
            .setOverrideDeadline(delay)
            .setPersisted(true)
            .setExtras(extras);
        var result = scheduler.schedule(builder.build());
        if (result != JobScheduler.RESULT_SUCCESS) {
            LogHelp.e(TAG, "AutoBackupHook: schedule NAS job failed: " + result, null);
            return;
        }
        saveNextTrigger(context, triggerAt);
        LogHelp.i(TAG, "AutoBackupHook: NAS job scheduled at " + formatTime(triggerAt)
            + " (delay " + (delay / 1000) + "s, retry " + getRetryCount(context) + ")");
    }

    /**
     * 取消备份应用原生 NAS 自动备份 Job
     */
    private static void cancelNasAutoBackupJob(Context context) {
        try {
            var scheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (scheduler != null) {
                scheduler.cancel(NAS_AUTO_BACKUP_JOB_ID);
            }
        } catch (Throwable e) {
            logError("AutoBackupHook: cancel NAS job failed", e);
        }
    }

    /**
     * 计算下一次触发时间：优先今天的时分，其次往后找第一个选中星期
     * 星期掩码与原生一致，bit0 表示周一、bit6 表示周日
     */
    private static long computeNextTriggerMillis(int days, int hour, int minute) {
        if (days == 0) {
            return 0L;
        }
        var now = System.currentTimeMillis();
        for (var offset = 0; offset < 8; offset++) {
            var candidate = Calendar.getInstance();
            candidate.setTimeInMillis(now);
            candidate.add(Calendar.DAY_OF_YEAR, offset);
            if (!isDaySelected(days, candidate.get(Calendar.DAY_OF_WEEK))) {
                continue;
            }
            candidate.set(Calendar.HOUR_OF_DAY, hour);
            candidate.set(Calendar.MINUTE, minute);
            candidate.set(Calendar.SECOND, 0);
            candidate.set(Calendar.MILLISECOND, 0);
            if (candidate.getTimeInMillis() > now) {
                return candidate.getTimeInMillis();
            }
        }
        return 0L;
    }

    /**
     * 判断当前星期是否被选中
     */
    private static boolean isDaySelected(int days, int calendarDay) {
        for (var i = 0; i < DAY_MAP.length; i++) {
            if (DAY_MAP[i] == calendarDay) {
                return (days & (1 << i)) != 0;
            }
        }
        return false;
    }

    /**
     * 轻提示，统一切回主线程
     */
    private static void showToast(Context context, String text) {
        try {
            if (context == null) {
                return;
            }
            new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(context, text, Toast.LENGTH_SHORT).show());
        } catch (Throwable ignored) {
            // 提示失败不影响主流程
        }
    }

    // ---------------------------------------------------------------- 更多设置页 UI

    /**
     * 在备份应用更多设置里追加 NAS 自动备份配置入口
     */
    private void hookMoreSettingsNasAutoBackup(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            var clazz = XposedHelpers.findClass("com.miui.backup.settings.MoreSettingsFragment", lpparam.classLoader);
            XposedHelpers.findAndHookMethod(clazz, "onCreatePreferences", Bundle.class, String.class, new XC_MethodHook() {
                /**
                 * 原生设置加载完成后追加 NAS 自动备份分组
                 */
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    addNasAutoBackupPreferences(param.thisObject, lpparam);
                }
            });
            XposedHelpers.findAndHookMethod(clazz, "onActivityResult", int.class, int.class, Intent.class, new XC_MethodHook() {
                /**
                 * 锁屏密码确认回来后按结果开启 NAS 自动备份
                 */
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if ((int) param.args[0] != REQUEST_CONFIRM_PASSWORD) {
                            return;
                        }
                        var context = (Context) XposedHelpers.callMethod(param.thisObject, "getActivity");
                        if (context == null) {
                            return;
                        }
                        saveAppContext(context);
                        onConfirmPasswordResult(context, (int) param.args[1] == android.app.Activity.RESULT_OK);
                    } catch (Throwable e) {
                        logError("AutoBackupHook: handle confirm password result failed", e);
                    }
                }
            });
        } catch (Throwable e) {
            logError("AutoBackupHook: hook more settings NAS auto backup failed", e);
        }
    }

    /**
     * 在更多设置里追加 NAS 自动备份分组
     * 日期和时间复用原生「自动备份」的控件与偏好键，保证和本地备份完全对齐
     */
    private static void addNasAutoBackupPreferences(Object fragment, XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            var context = (Context) XposedHelpers.callMethod(fragment, "getActivity");
            if (context == null) {
                return;
            }
            saveAppContext(context);
            var screen = XposedHelpers.callMethod(fragment, "getPreferenceScreen");
            if (screen == null || XposedHelpers.callMethod(fragment, "findPreference", KEY_NAS_AUTO_BACKUP) != null) {
                return;
            }

            var category = createPreference("androidx.preference.PreferenceCategory", context, lpparam);
            XposedHelpers.callMethod(category, "setTitle", localizedText(context, "智能存储自动备份", "Smart Storage auto backup"));
            XposedHelpers.callMethod(screen, "addPreference", category);

            var enabled = isNasAutoBackupEnabled(context);
            var checkBox = createPreference("androidx.preference.CheckBoxPreference", context, lpparam);
            XposedHelpers.callMethod(checkBox, "setKey", KEY_NAS_AUTO_BACKUP);
            disablePreferencePersist(checkBox);
            XposedHelpers.callMethod(checkBox, "setTitle", localizedText(context, "开启 NAS 自动备份", "Enable NAS auto backup"));
            XposedHelpers.callMethod(checkBox, "setSummary", buildNasAutoBackupSummary(context, enabled));
            XposedHelpers.callMethod(checkBox, "setChecked", enabled);
            XposedHelpers.callMethod(checkBox, "setOnPreferenceChangeListener", createNasAutoBackupChangeListener(fragment, lpparam));
            XposedHelpers.callMethod(category, "addPreference", checkBox);

            var date = createPreference("com.miui.backup.widget.ValuePreference", context, lpparam);
            XposedHelpers.callMethod(date, "setKey", KEY_NAS_AUTO_BACKUP_DATE);
            disablePreferencePersist(date);
            XposedHelpers.callMethod(date, "setTitle", localizedText(context, "备份日期", "Backup date"));
            setPreferenceValue(date, buildDateText(context));
            showPreferenceRightArrow(date);
            XposedHelpers.callMethod(date, "setOnPreferenceClickListener", createPreferenceClickListener(lpparam, preference -> {
                // 原生行在本地自动备份关闭时是禁用的，临时放开再点，拿到和本地备份一样的弹窗
                openNativePreference(fragment, PREF_KEY_DATE);
                return true;
            }));
            XposedHelpers.callMethod(category, "addPreference", date);

            var time = createPreference("com.miui.backup.widget.ValuePreference", context, lpparam);
            XposedHelpers.callMethod(time, "setKey", KEY_NAS_AUTO_BACKUP_TIME);
            disablePreferencePersist(time);
            XposedHelpers.callMethod(time, "setTitle", localizedText(context, "备份时间", "Backup time"));
            setPreferenceValue(time, buildTimeText(context));
            showPreferenceRightArrow(time);
            XposedHelpers.callMethod(time, "setOnPreferenceClickListener", createPreferenceClickListener(lpparam, preference -> {
                openNativePreference(fragment, PREF_KEY_TIME);
                return true;
            }));
            XposedHelpers.callMethod(category, "addPreference", time);

            var items = createPreference("com.miui.backup.widget.ValuePreference", context, lpparam);
            XposedHelpers.callMethod(items, "setKey", KEY_NAS_AUTO_BACKUP_ITEMS);
            disablePreferencePersist(items);
            XposedHelpers.callMethod(items, "setTitle", localizedText(context, "备份项目", "Backup items"));
            setPreferenceValue(items, buildItemsText(context));
            showPreferenceRightArrow(items);
            XposedHelpers.callMethod(items, "setOnPreferenceClickListener", createPreferenceClickListener(lpparam, preference -> {
                openNativeItemsChooser(fragment, context, lpparam);
                return true;
            }));
            XposedHelpers.callMethod(category, "addPreference", items);

            saveNasAutoBackupPreferenceRefs(checkBox, date, time, items);
            refreshNasAutoBackupRowsEnabled(context);

            // 打开设置页时按当前开关状态重排一次，避免重启或任务被系统清掉后不再自愈
            if (enabled) {
                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                    try {
                        syncNasAutoBackupSchedule(context);
                    } catch (Throwable e) {
                        logError("AutoBackupHook: restore NAS auto backup schedule failed", e);
                    }
                }, SCHEDULE_REFRESH_DELAY_MS);
            }
        } catch (Throwable e) {
            logError("AutoBackupHook: add NAS auto backup preferences failed", e);
        }
    }

    /**
     * 点原生「备份日期/备份时间」那一行，复用它的弹窗和偏好写入
     * 本地自动备份关闭时原生会禁用这几行，这里临时放开，点完还原
     */
    private static void openNativePreference(Object fragment, String key) {
        try {
            var preference = XposedHelpers.callMethod(fragment, "findPreference", key);
            if (preference == null) {
                return;
            }
            var enabled = (Boolean) XposedHelpers.callMethod(preference, "isEnabled");
            XposedHelpers.callMethod(preference, "setEnabled", true);
            try {
                XposedHelpers.callMethod(preference, "performClick");
            } finally {
                if (!enabled) {
                    XposedHelpers.callMethod(preference, "setEnabled", false);
                }
            }
        } catch (Throwable e) {
            logError("AutoBackupHook: open native preference " + key + " failed", e);
        }
    }

    /**
     * 打开原生的自动备份项目选择页，和本地备份共用同一个界面
     * 选完由原生写 pref_auto_backup_pkgfeatures0/1，模块再镜像成 NAS 项目
     */
    private static void openNativeItemsChooser(Object fragment, Context context, XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            var clazz = XposedHelpers.findClass(AUTO_BACKUP_CHOOSE_ACTIVITY, lpparam.classLoader);
            var intent = new android.content.Intent(context, clazz);
            XposedHelpers.callMethod(fragment, "startActivityForResult", intent, REQUEST_CHOOSE_ITEMS);
        } catch (Throwable e) {
            logError("AutoBackupHook: open native items chooser failed", e);
        }
    }

    /**
     * 使用目标应用类加载器创建 Preference 对象
     */
    private static Object createPreference(String className, Context context, XC_LoadPackage.LoadPackageParam lpparam) throws Exception {
        var clazz = XposedHelpers.findClass(className, lpparam.classLoader);
        return clazz.getConstructor(Context.class).newInstance(context);
    }

    /**
     * 创建通用 Preference 点击监听
     */
    private static Object createPreferenceClickListener(XC_LoadPackage.LoadPackageParam lpparam, PreferenceClickHandler handler) throws Exception {
        var listenerClass = XposedHelpers.findClass("androidx.preference.Preference$OnPreferenceClickListener", lpparam.classLoader);
        var invocationHandler = (InvocationHandler) (proxy, method, args) -> {
            if (!"onPreferenceClick".equals(method.getName())) {
                return null;
            }
            return handler.onClick(args[0]);
        };
        return Proxy.newProxyInstance(lpparam.classLoader, new Class[]{listenerClass}, invocationHandler);
    }

    /**
     * 创建 NAS 自动备份开关监听：开启前先做和原生一致的密码校验
     */
    private static Object createNasAutoBackupChangeListener(Object fragment, XC_LoadPackage.LoadPackageParam lpparam) throws Exception {
        var listenerClass = XposedHelpers.findClass("androidx.preference.Preference$OnPreferenceChangeListener", lpparam.classLoader);
        return Proxy.newProxyInstance(lpparam.classLoader, new Class[]{listenerClass}, (proxy, method, args) -> {
            if (!"onPreferenceChange".equals(method.getName())) {
                return null;
            }
            var preference = args[0];
            var enabled = ((Boolean) args[1]).booleanValue();
            var context = (Context) XposedHelpers.callMethod(preference, "getContext");
            if (!enabled) {
                return applyNasAutoBackupSwitch(context, preference, false);
            }
            if (isLockScreenSecured(context)) {
                startConfirmLockPassword(context, fragment, lpparam);
                // 密码通过后在 onActivityResult 里开启，开关先保持关闭
                return false;
            }
            return applyNasAutoBackupSwitch(context, preference, true);
        });
    }

    /**
     * 写入开关状态、刷新说明与各行可用状态并给出提示
     */
    private static boolean applyNasAutoBackupSwitch(Context context, Object preference, boolean enabled) {
        if (enabled && resolveLocalBackupPackages(context).isEmpty()) {
            if (preference != null) {
                XposedHelpers.callMethod(preference, "setChecked", false);
                XposedHelpers.callMethod(preference, "setSummary", buildNasAutoBackupSummary(context, false));
            }
            refreshNasAutoBackupRowsEnabled(context);
            showToast(context, localizedText(context, "请先选择自动备份项目，再开启 NAS 自动备份",
                "Please select backup apps before enabling NAS auto backup"));
            return false;
        }
        var success = enabled ? enableNasAutoBackup(context) : disableNasAutoBackup(context);
        var actual = success ? enabled : isNasAutoBackupEnabled(context);
        if (preference != null) {
            XposedHelpers.callMethod(preference, "setChecked", actual);
            XposedHelpers.callMethod(preference, "setSummary", buildNasAutoBackupSummary(context, actual));
        }
        refreshNasAutoBackupRowsEnabled(context);
        showToast(context, success
            ? localizedText(context, "NAS 自动备份已更新", "NAS auto backup updated")
            : localizedText(context, "NAS 自动备份设置失败", "Failed to update NAS auto backup"));
        return success;
    }

    /**
     * 是否设置了锁屏密码，直接问系统的 LockPatternUtils，不碰备份应用的混淆方法
     */
    private static boolean isLockScreenSecured(Context context) {
        try {
            var clazz = Class.forName("com.android.internal.widget.LockPatternUtils");
            var lockPatternUtils = clazz.getConstructor(Context.class).newInstance(context);
            var method = clazz.getDeclaredMethod("isSecure", int.class);
            method.setAccessible(true);
            var userId = android.os.Process.myUid() / 100000;
            return (Boolean) method.invoke(lockPatternUtils, userId);
        } catch (Throwable e) {
            logError("AutoBackupHook: check lockscreen failed", e);
            showToast(context, localizedText(context, "无法检测锁屏状态，请稍后重试",
                "Unable to check lockscreen state, please try again"));
            // 检测失败按已设密码处理，避免静默跳过密码确认
            return true;
        }
    }

    /**
     * 拉起系统的通用密码确认页，结果回到 onActivityResult
     */
    private static void startConfirmLockPassword(Context context, Object fragment, XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            var intent = new Intent();
            intent.setComponent(new ComponentName("com.android.settings", "com.android.settings.MiuiConfirmCommonPassword"));
            XposedHelpers.callMethod(fragment, "startActivityForResult", intent, REQUEST_CONFIRM_PASSWORD);
        } catch (Throwable e) {
            logError("AutoBackupHook: start confirm password failed", e);
            showToast(context, localizedText(context, "无法打开密码确认页，请稍后重试",
                "Unable to open password confirmation, please try again"));
        }
    }

    /**
     * 密码校验通过后按当前状态打开 NAS 自动备份
     */
    private static void onConfirmPasswordResult(Context context, boolean passed) {
        var switchPreference = nasSwitchPreferenceRef.get();
        if (!passed) {
            showToast(context, localizedText(context, "密码校验失败，未开启 NAS 自动备份", "Password check failed, NAS auto backup stays off"));
            if (switchPreference != null) {
                XposedHelpers.callMethod(switchPreference, "setChecked", false);
            }
            return;
        }
        applyNasAutoBackupSwitch(context, switchPreference, true);
    }

    /**
     * 启用 NAS 自动备份，日期/时间/项目沿用原生自动备份设置；未选项目时不启用
     */
    private static boolean enableNasAutoBackup(Context context) {
        try {
            var deviceId = ConfigHelp.getString("device_id", "");
            var deviceName = ConfigHelp.getString("device_name", "");
            if (deviceId.isEmpty() || deviceName.isEmpty()) {
                LogHelp.e(TAG, "AutoBackupHook: enable NAS auto backup failed: device info is empty", null);
                return false;
            }
            if (resolveLocalBackupPackages(context).isEmpty()) {
                LogHelp.w(TAG, "AutoBackupHook: enable NAS auto backup failed: backup items is empty");
                return false;
            }
            writeNasAutoBackupBasePreferences(context, true, deviceId, deviceName);
            // 项目以原生自动备份的选择为准
            mirrorLocalItemsToNas(context);
            syncNasAutoBackupSchedule(context);
            return true;
        } catch (Throwable e) {
            logError("AutoBackupHook: enable NAS auto backup failed", e);
            return false;
        }
    }

    /**
     * 写入 NAS 自动备份基础偏好键，让 AutoBackupService 继续走原生 NAS 任务链路
     */
    private static void writeNasAutoBackupBasePreferences(Context context, boolean enabled, String deviceId, String deviceName) {
        var prefs = getAutoBackupPreferences(context);
        var needDate = !prefs.contains(PREF_KEY_DATE);
        var needHour = !prefs.contains(PREF_KEY_HOUR);
        var needMinute = !prefs.contains(PREF_KEY_MINUTE);
        writeInternally(context, editor -> {
            editor.putBoolean(PREF_KEY_NAS_TASK, enabled)
                .putString(PREF_KEY_NAS_DEVICE_ID, deviceId)
                .putString(PREF_KEY_NAS_DEVICE_NAME, deviceName);
            if (needDate) {
                editor.putInt(PREF_KEY_DATE, NAS_AUTO_BACKUP_DAYS_ALL);
            }
            if (needHour) {
                editor.putInt(PREF_KEY_HOUR, NAS_AUTO_BACKUP_HOUR);
            }
            if (needMinute) {
                editor.putInt(PREF_KEY_MINUTE, NAS_AUTO_BACKUP_MINUTE);
            }
        });
    }

    /**
     * 把原生自动备份选中的应用镜像成 NAS 自动备份项目
     */
    private static void mirrorLocalItemsToNas(Context context) {
        var packages = resolveLocalBackupPackages(context);
        // 空集合也要写进去：原生 getNASAutoBackupPackages 直接 new ArrayList<>(StringSet)，缺键会 NPE
        writeInternally(context, editor -> editor.putStringSet(PREF_KEY_NAS_PACKAGES, packages));
        LogHelp.i(TAG, "AutoBackupHook: NAS backup items synced from auto backup, count=" + packages.size());
    }

    /**
     * 读取原生「自动备份」里选中的应用，作为 NAS 自动备份项目
     * 原生按 "包名 特性" 分用户 0/1 存两份，NAS 只需要包名
     */
    private static HashSet<String> resolveLocalBackupPackages(Context context) {
        var prefs = getAutoBackupPreferences(context);
        if (prefs.getBoolean(PREF_KEY_LOCAL_ALL_USER_APP, false)) {
            return collectUserPackages(context);
        }
        var packages = new HashSet<String>();
        var hasStored = false;
        for (var user = 0; user <= 1; user++) {
            var stored = prefs.getStringSet(PREF_KEY_LOCAL_PACKAGES_PREFIX + user, null);
            if (stored == null) {
                continue;
            }
            hasStored = true;
            for (var item : stored) {
                if (item == null || item.isEmpty()) {
                    continue;
                }
                var packageName = item.trim();
                var spaceIndex = packageName.indexOf(' ');
                if (spaceIndex >= 0) {
                    packageName = packageName.substring(0, spaceIndex);
                }
                if (!packageName.isEmpty()) {
                    packages.add(packageName);
                }
            }
        }
        // 没选过项目就返回空：默认成"全部第三方应用"会让自动备份把整机应用都传上去
        return hasStored ? packages : new HashSet<>();
    }

    /**
     * 关闭 NAS 自动备份，并取消备份应用的 NAS 自动备份 Job
     */
    private static boolean disableNasAutoBackup(Context context) {
        try {
            writeInternally(context, editor -> editor.putBoolean(PREF_KEY_NAS_TASK, false));
            resetRetryCount(context);
            cancelNasAutoBackupJob(context);
            clearNextTrigger(context);
            return true;
        } catch (Throwable e) {
            logError("AutoBackupHook: disable NAS auto backup failed", e);
            return false;
        }
    }

    /**
     * 模块自己写原生偏好时跳过监听回调
     * edit()/putXxx()/apply() 必须全在标记内，hook 命中的是 putXxx 而不是 apply
     */
    private static void writeInternally(Context context, PrefWriter writer) {
        INTERNAL_WRITE.set(Boolean.TRUE);
        try {
            var editor = getAutoBackupPreferences(context).edit();
            writer.write(editor);
            editor.apply();
        } finally {
            INTERNAL_WRITE.remove();
        }
    }

    /**
     * 缓存备份应用上下文，供原生偏好写入回调异步刷新调度使用
     */
    private static void saveAppContext(Context context) {
        appContext = context.getApplicationContext() == null ? context : context.getApplicationContext();
    }

    /**
     * 缓存虚拟 NAS 自动备份 Preference 引用，用于原生控件修改后同步刷新显示
     */
    private static void saveNasAutoBackupPreferenceRefs(Object switchPreference, Object datePreference, Object timePreference, Object itemsPreference) {
        nasSwitchPreferenceRef = new WeakReference<>(switchPreference);
        nasDatePreferenceRef = new WeakReference<>(datePreference);
        nasTimePreferenceRef = new WeakReference<>(timePreference);
        nasItemsPreferenceRef = new WeakReference<>(itemsPreference);
    }

    /**
     * 刷新虚拟 NAS 自动备份开关说明、日期、时间、项目数
     */
    private static void refreshNasAutoBackupPreferenceViews(Context context) {
        var datePreference = nasDatePreferenceRef.get();
        if (datePreference != null) {
            setPreferenceValue(datePreference, buildDateText(context));
        }
        var timePreference = nasTimePreferenceRef.get();
        if (timePreference != null) {
            setPreferenceValue(timePreference, buildTimeText(context));
        }
        var itemsPreference = nasItemsPreferenceRef.get();
        if (itemsPreference != null) {
            setPreferenceValue(itemsPreference, buildItemsText(context));
        }
        var switchPreference = nasSwitchPreferenceRef.get();
        if (switchPreference != null) {
            XposedHelpers.callMethod(switchPreference, "setSummary", buildNasAutoBackupSummary(context, isNasAutoBackupEnabled(context)));
        }
        refreshNasAutoBackupRowsEnabled(context);
    }

    /**
     * 开关关闭时日期、时间、项目和本地自动备份一样不可点
     */
    private static void refreshNasAutoBackupRowsEnabled(Context context) {
        var enabled = isNasAutoBackupEnabled(context);
        for (var ref : new WeakReference<?>[]{nasDatePreferenceRef, nasTimePreferenceRef, nasItemsPreferenceRef}) {
            var preference = ref.get();
            if (preference != null) {
                XposedHelpers.callMethod(preference, "setEnabled", enabled);
            }
        }
    }

    // ---------------------------------------------------------------- 状态读取

    /**
     * 读取备份应用原生偏好文件
     */
    private static android.content.SharedPreferences getAutoBackupPreferences(Context context) {
        return context.getSharedPreferences(context.getPackageName() + PREF_NAME_SUFFIX, Context.MODE_PRIVATE);
    }

    /**
     * 读取 NAS 自动备份开关状态
     */
    private static boolean isNasAutoBackupEnabled(Context context) {
        return getAutoBackupPreferences(context).getBoolean(PREF_KEY_NAS_TASK, false);
    }

    /**
     * 读取自动备份日期编码，默认每天
     */
    private static int getAutoBackupDate(Context context) {
        return getAutoBackupPreferences(context).getInt(PREF_KEY_DATE, NAS_AUTO_BACKUP_DAYS_ALL);
    }

    /**
     * 读取自动备份小时
     */
    private static int getAutoBackupHour(Context context) {
        return getAutoBackupPreferences(context).getInt(PREF_KEY_HOUR, NAS_AUTO_BACKUP_HOUR);
    }

    /**
     * 读取自动备份分钟
     */
    private static int getAutoBackupMinute(Context context) {
        return getAutoBackupPreferences(context).getInt(PREF_KEY_MINUTE, NAS_AUTO_BACKUP_MINUTE);
    }

    /**
     * 读取 NAS 自动备份应用包名
     */
    private static HashSet<String> getNasBackupPackages(Context context) {
        var packages = getAutoBackupPreferences(context).getStringSet(PREF_KEY_NAS_PACKAGES, null);
        return packages == null ? new HashSet<>() : new HashSet<>(packages);
    }

    /**
     * 读取重试次数
     */
    private static int getRetryCount(Context context) {
        return getAutoBackupPreferences(context).getInt(KEY_NAS_AUTO_BACKUP_RETRY, 0);
    }

    /**
     * 写入重试次数
     */
    private static void setRetryCount(Context context, int retry) {
        writeInternally(context, editor -> editor.putInt(KEY_NAS_AUTO_BACKUP_RETRY, retry));
    }

    /**
     * 清零重试次数
     */
    private static void resetRetryCount(Context context) {
        if (getRetryCount(context) != 0) {
            setRetryCount(context, 0);
        }
    }

    /**
     * 记录下一次触发时间，供设置页展示
     */
    private static void saveNextTrigger(Context context, long triggerAt) {
        writeInternally(context, editor -> editor.putLong(KEY_NAS_AUTO_BACKUP_NEXT, triggerAt));
    }

    /**
     * 清空下一次触发时间
     */
    private static void clearNextTrigger(Context context) {
        writeInternally(context, editor -> editor.remove(KEY_NAS_AUTO_BACKUP_NEXT));
    }

    /**
     * 读取下一次触发时间
     */
    private static long getNextTrigger(Context context) {
        return getAutoBackupPreferences(context).getLong(KEY_NAS_AUTO_BACKUP_NEXT, 0L);
    }

    // ---------------------------------------------------------------- 文案

    /**
     * 生成 NAS 自动备份状态说明
     */
    private static String buildNasAutoBackupSummary(Context context, boolean enabled) {
        if (!enabled) {
            return localizedText(context, "关闭后不再调度 NAS 自动备份", "NAS auto backup will not be scheduled while disabled");
        }
        var next = getNextTrigger(context);
        if (next <= 0) {
            return localizedText(context, "已开启", "Enabled");
        }
        return localizedText(context, "下次 " + formatTime(next), "Next " + formatTime(next));
    }

    /**
     * 生成日期显示文本
     */
    private static String buildDateText(Context context) {
        var days = getAutoBackupDate(context);
        if (days == 0) {
            return localizedText(context, "从不", "Never");
        }
        if (days == NAS_AUTO_BACKUP_DAYS_ALL) {
            return localizedText(context, "每天", "Every day");
        }
        var names = new ArrayList<String>();
        var dayKeys = isChinese(context) ? DAY_KEYS_ZH : DAY_KEYS_EN;
        for (var i = 0; i < dayKeys.length; i++) {
            if ((days & (1 << i)) != 0) {
                names.add(dayKeys[i]);
            }
        }
        return android.text.TextUtils.join(isChinese(context) ? "、" : ", ", names);
    }

    /**
     * 生成时间显示文本
     */
    private static String buildTimeText(Context context) {
        var calendar = Calendar.getInstance();
        calendar.set(Calendar.HOUR_OF_DAY, getAutoBackupHour(context));
        calendar.set(Calendar.MINUTE, getAutoBackupMinute(context));
        return DateFormat.format(DateFormat.is24HourFormat(context) ? "kk:mm" : "h:mm aa", calendar).toString();
    }

    /**
     * 生成项目显示文本
     */
    private static String buildItemsText(Context context) {
        var count = getNasBackupPackages(context).size();
        if (count <= 0) {
            return localizedText(context, "未选择应用", "No apps selected");
        }
        return isChinese(context) ? "应用数 " + count : count + " apps";
    }

    /**
     * 格式化时间点，用于日志和摘要
     */
    private static String formatTime(long timeMillis) {
        return new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(new Date(timeMillis));
    }

    /**
     * 设置 ValuePreference 的右侧值，失败时退回摘要
     */
    private static void setPreferenceValue(Object preference, String value) {
        try {
            XposedHelpers.callMethod(preference, "setValue", value);
        } catch (Throwable e) {
            XposedHelpers.callMethod(preference, "setSummary", value);
        }
    }

    /**
     * 收集设备上所有第三方应用包名，镜像原生「全部用户应用」选项
     */
    private static HashSet<String> collectUserPackages(Context context) {
        var packages = new HashSet<String>();
        var packageManager = context.getPackageManager();
        for (var info : packageManager.getInstalledApplications(0)) {
            if ((info.flags & ApplicationInfo.FLAG_SYSTEM) == 0 && !context.getPackageName().equals(info.packageName)) {
                packages.add(info.packageName);
            }
        }
        return packages;
    }

    /**
     * 显示右侧箭头，和原生ValuePreference一致，设一个无法解析的Intent让androidx自行绘制
     * 原生只在没有点击监听时才这么做，模块的虚拟项都带监听，所以这里直接设Intent
     */
    private static void showPreferenceRightArrow(Object preference) {
        try {
            XposedHelpers.callMethod(preference, "setIntent", new Intent("com.android.settings.TEST_ARROW"));
        } catch (Throwable e) {
            logError("AutoBackupHook: show preference right arrow failed", e);
        }
    }

    /**
     * 虚拟项不写偏好文件，状态一律以原生键为准，避免往备份应用的默认偏好里塞垃圾键
     */
    private static void disablePreferencePersist(Object preference) {
        try {
            XposedHelpers.callMethod(preference, "setPersistent", false);
        } catch (Throwable e) {
            logError("AutoBackupHook: disable preference persist failed", e);
        }
    }

    /**
     * 按当前系统语言在中文和英文文案之间取一个
     */
    private static String localizedText(Context context, String zh, String en) {
        return isChinese(context) ? zh : en;
    }

    /**
     * 当前系统语言是否为中文
     */
    private static boolean isChinese(Context context) {
        try {
            var locale = context.getResources().getConfiguration().getLocales().get(0);
            return "zh".equalsIgnoreCase(locale.getLanguage());
        } catch (Throwable ignored) {
            return "zh".equalsIgnoreCase(Locale.getDefault().getLanguage());
        }
    }

    /**
     * 统一记录 NAS 自动备份 Hook 异常
     */
    private static void logError(String message, Throwable e) {
        LogHelp.e(TAG, message + ": " + e.getClass().getSimpleName() + ": " + e.getMessage(), e);
    }

    /**
     * Preference 点击回调
     */
    private interface PreferenceClickHandler {
        /**
         * 处理 Preference 点击事件
         */
        boolean onClick(Object preference);
    }

    /**
     * 模块内部偏好写入回调，写入全程持有内部标记
     */
    private interface PrefWriter {
        /**
         * 写入偏好键
         */
        void write(android.content.SharedPreferences.Editor editor);
    }
}