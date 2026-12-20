package com.zgcwkj.xpmibackup.hook;

import android.content.Context;
import android.content.Intent;
import android.widget.ImageView;
import com.zgcwkj.comm.LogHelp;
import com.zgcwkj.xpmibackup.R;

import java.util.List;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 设置APP入口Hook
 * 在小米设置APP中注入"云备份助手"入口，并让智能存储功能始终可见
 *
 * 作用原理：
 * 1. hook MiuiSettings.updateHeaderList → 在设置列表中间（“小米澎湃AI”下方）插入“云备份助手”入口
 * 2. hook SmartStorageController.getAvailabilityStatus → 强制返回0（功能可用）
 * 3. hook SmartStorageBackupHelper.isSupported → 强制返回true（已支持）
 * 4. hook SmartStorageController.addDevicePreference → 替换设备描述文字
 * 设备列表由 BackupHook 在备份应用进程里 hook BackupNasDeviceProvider.query 提供
 */
public class SettingsHook {

    private static final String TAG = "XpMiBackup";
    private static final String MODULE_PACKAGE = "com.zgcwkj.xpmibackup";
    private static final String MODULE_ACTIVITY = "com.zgcwkj.xpmibackup.MainActivity";
    /**
     * 找不到锚点项时模块入口最多插到列表的这个位置
     */
    private static final int HEADER_INSERT_LIMIT = 25;

    /**
     * 注册所有设置相关Hook
     * @param lpparam Xposed加载包参数，包含目标APP的ClassLoader和包信息
     */
    public void hook(XC_LoadPackage.LoadPackageParam lpparam) {
        // 配置程序入口
        hookUpdateHeaderList(lpparam);
        hookHeaderIconSize(lpparam);
        // 强制支持智能存储备份
        hookGetAvailabilityStatus(lpparam);
        hookIsSupported(lpparam);
        hookSmartStorageSummary(lpparam);
    }

    /**
     * 拦截MiuiSettings.updateHeaderList()
     * 原始方法根据设备能力过滤设置主页的header列表
     * 在设置列表中间位置插入自定义"云备份助手"入口，
     * 点击后跳转到云备份助手配置界面(MainActivity)
     *
     * 注入流程：
     * 1. 优先按R.id.xiao_mi_hyperos_ai定位“小米澎湃AI”并插到它后面，
     *    找不到时插到固定位置，列表不够长就追加到末尾
     * 2. 防重复检查，避免多次调用导致重复插入
     * 3. 创建MIUI风格的PreferenceActivity.Header对象（非标准android.preference）
     * 4. 设置标题、设置APP图标资源、跳转Intent，并同步中间卡片的groupId
     * 5. 插入到锚点项后面
     *
     * 每一步失败都会写日志，不静默放弃
     */
    private void hookUpdateHeaderList(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            var clazz = XposedHelpers.findClass("com.android.settings.MiuiSettings", lpparam.classLoader);
            XposedHelpers.findAndHookMethod(clazz, "updateHeaderList", List.class,
                new XC_MethodHook() {
                    /**
                     * 设置主页列表更新后把模块入口插入到备份设置附近
                     */
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        try {
                            var list = headerList(param.args[0]);
                            if (list == null || list.isEmpty()) {
                                LogHelp.w(TAG, "settings header list is empty, skip inject");
                                return;
                            }

                            if (isOurHeader(list)) {
                                return;
                            }

                            var anchorIndex = findAnchorIndex(param.thisObject, list, lpparam);
                            var insertIndex = anchorIndex >= 0
                                ? anchorIndex + 1
                                : Math.min(HEADER_INSERT_LIMIT, list.size());

                            var title = entryTitle(param.thisObject);
                            var iconRes = settingsAppIconRes(param.thisObject);
                            if (title == null || title.isEmpty()) {
                                LogHelp.w(TAG, "settings entry title not resolved, skip inject");
                                return;
                            }
                            if (iconRes <= 0) {
                                LogHelp.w(TAG, "settings entry icon not resolved, inject without icon");
                            }

                            // 创建MIUI Header（必须使用settingslib.miuisettings的Header类，否则ClassCastException）
                            var headerClass = Class.forName(
                                "com.android.settingslib.miuisettings.preference.PreferenceActivity$Header",
                                false,
                                lpparam.classLoader
                            );
                            var header = headerClass.getDeclaredConstructor().newInstance();
                            XposedHelpers.setObjectField(header, "title", title);
                            XposedHelpers.setIntField(header, "iconRes", iconRes);

                            var intent = new Intent();
                            intent.setClassName(MODULE_PACKAGE, MODULE_ACTIVITY);
                            XposedHelpers.setObjectField(header, "intent", intent);

                            if (anchorIndex >= 0) {
                                copyHeaderGroupId(list.get(anchorIndex), header);
                            }
                            list.add(insertIndex, header);
                            LogHelp.i(TAG, "settings entry injected at " + insertIndex + ", anchor=" + anchorIndex + ", size=" + list.size());
                        } catch (Throwable e) {
                            logError("settings header inject failed", e);
                        }
                    }
                });
        } catch (Throwable e) {
            logError("hookUpdateHeaderList failed", e);
        }
    }

    /**
     * 对齐设置主页Header图标尺寸
     * 部分系统会把外部注入的图标按异常尺寸显示，这里复用设置页自己的mNormalIconSize
     */
    private void hookHeaderIconSize(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            var clazz = XposedHelpers.findClass("com.android.settings.MiuiSettings$HeaderAdapter", lpparam.classLoader);
            XposedBridge.hookAllMethods(clazz, "setIcon", new XC_MethodHook() {
                /**
                 * 设置主页图标渲染后修正模块入口的图标尺寸
                 */
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    try {
                        if (param.args == null || param.args.length < 2 || !isOurHeader(param.args[1])) {
                            return;
                        }
                        var icon = (ImageView) XposedHelpers.getObjectField(param.args[0], "icon");
                        if (icon == null || icon.getLayoutParams() == null) {
                            return;
                        }
                        applySettingsEntryIcon(icon);
                        var iconSize = settingsHeaderIconSize(param.thisObject, icon);
                        if (iconSize <= 0) {
                            return;
                        }
                        var lp = icon.getLayoutParams();
                        lp.width = iconSize;
                        lp.height = iconSize;
                        icon.setLayoutParams(lp);
                        icon.setMinimumWidth(iconSize);
                        icon.setMinimumHeight(iconSize);
                        icon.setMaxWidth(iconSize);
                        icon.setMaxHeight(iconSize);
                        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
                    } catch (Throwable e) {
                        logError("settings header icon size adjust failed", e);
                    }
                }
            });
        } catch (Throwable e) {
            logError("hookHeaderIconSize failed", e);
        }
    }

    /**
     * 使用设置入口图标作为Header图标
     */
    private void applySettingsEntryIcon(ImageView icon) {
        try {
            var context = icon.getContext().createPackageContext(MODULE_PACKAGE, Context.CONTEXT_IGNORE_SECURITY);
            icon.setImageDrawable(context.getDrawable(R.drawable.ic_misettings));
            icon.setPadding(0, 0, 0, 0);
        } catch (Throwable e) {
            logError("load settings entry icon failed", e);
        }
    }

    /**
     * 读取设置主页普通Header图标大小
     */
    private int settingsHeaderIconSize(Object adapter, ImageView icon) {
        var normalIconSize = normalHeaderIconSize(adapter);
        if (normalIconSize > 0) {
            return normalIconSize;
        }
        var drawable = icon.getDrawable();
        if (drawable != null) {
            return Math.max(drawable.getIntrinsicWidth(), drawable.getIntrinsicHeight());
        }
        return 0;
    }

    /**
     * 读取设置主页HeaderAdapter对应的mNormalIconSize字段
     */
    private int normalHeaderIconSize(Object adapter) {
        try {
            var owner = XposedHelpers.getSurroundingThis(adapter);
            return XposedHelpers.getIntField(owner, "mNormalIconSize");
        } catch (Throwable ignored) {
        }
        try {
            return XposedHelpers.getIntField(adapter, "mNormalIconSize");
        } catch (Throwable ignored) {
        }
        return 0;
    }

    /**
     * 查找注入锚点位置
     * 优先按R.id.xiao_mi_hyperos_ai定位“小米澎湃AI”，插到它后面使其处于设置列表中间；
     * 找不到返回-1，由调用方按参考实现插到第25项或末尾
     */
    private int findAnchorIndex(Object owner, List<?> list, XC_LoadPackage.LoadPackageParam lpparam) {
        var middleId = settingsIdRes(owner, lpparam, "xiao_mi_hyperos_ai");
        if (middleId <= 0) {
            LogHelp.w(TAG, "settings middle anchor id not found, fallback middle position");
            return -1;
        }
        for (var i = 0; i < list.size(); i++) {
            if (headerId(list.get(i)) == middleId) {
                return i;
            }
        }
        LogHelp.w(TAG, "settings middle anchor xiao_mi_hyperos_ai not found, fallback middle position");
        return -1;
    }

    /**
     * 读取设置R.id里的资源值，优先R$id静态字段，取不到再按资源名查找，失败返回-1
     */
    private long settingsIdRes(Object owner, XC_LoadPackage.LoadPackageParam lpparam, String name) {
        try {
            var rId = XposedHelpers.findClass("com.android.settings.R$id", lpparam.classLoader);
            return XposedHelpers.getStaticIntField(rId, name);
        } catch (Throwable ignored) {
        }
        if (owner instanceof Context) {
            try {
                var context = (Context) owner;
                var id = context.getResources().getIdentifier(name, "id", context.getPackageName());
                if (id > 0) {
                    return id;
                }
            } catch (Throwable ignored) {
            }
        }
        return -1;
    }

    /**
     * 复制锚点Header的groupId，让注入项和“小米澎湃AI”处于同一分组卡片
     */
    private void copyHeaderGroupId(Object source, Object target) {
        try {
            XposedHelpers.setIntField(target, "groupId", XposedHelpers.getIntField(source, "groupId"));
        } catch (Throwable ignored) {
        }
    }

    /**
     * 读取Header的id字段，取不到返回-1
     */
    private long headerId(Object header) {
        try {
            return XposedHelpers.getLongField(header, "id");
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /**
     * 判断列表里是否已经存在模块入口
     */
    private boolean isOurHeader(List<?> list) {
        for (var header : list) {
            if (isOurHeader(header)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 将反射拿到的Header列表转换成可插入的列表
     */
    @SuppressWarnings("unchecked")
    private List<Object> headerList(Object value) {
        if (value instanceof List) {
            return (List<Object>) value;
        }
        return null;
    }

    /**
     * 判断是否为模块入口
     */
    private boolean isOurHeader(Object header) {
        try {
            var intent = XposedHelpers.getObjectField(header, "intent");
            if (intent instanceof Intent) {
                var component = ((Intent) intent).getComponent();
                return component != null
                    && MODULE_PACKAGE.equals(component.getPackageName())
                    && MODULE_ACTIVITY.equals(component.getClassName());
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * 获取当前语言入口标题
     */
    private String entryTitle(Object owner) {
        if (owner instanceof Context) {
            try {
                var context = ((Context) owner).createPackageContext(MODULE_PACKAGE, Context.CONTEXT_IGNORE_SECURITY);
                return context.getString(R.string.settings_name);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /**
     * 读取设置APP图标资源
     */
    private int settingsAppIconRes(Object owner) {
        if (owner instanceof Context) {
            try {
                var iconRes = ((Context) owner).getApplicationInfo().icon;
                if (iconRes > 0) {
                    return iconRes;
                }
            } catch (Throwable ignored) {
            }
        }
        return 0;
    }

    /**
     * 拦截SmartStorageController.getAvailabilityStatus()
     * 原始方法会检查设备是否支持智能存储，非小米NAS设备返回"不可用"
     * 强制返回0表示"功能可用"，使设置中始终显示智能存储备份入口
     */
    private void hookGetAvailabilityStatus(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            var clazz = XposedHelpers.findClass("com.android.settings.backup.SmartStorageController", lpparam.classLoader);
            XposedHelpers.findAndHookMethod(clazz, "getAvailabilityStatus", new XC_MethodHook() {
                /**
                 * 智能存储可用性查询前强制返回可用
                 */
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    param.setResult(0);
                }
            });
        } catch (Throwable e) {
            logError("hookGetAvailabilityStatus failed", e);
        }
    }

    /**
     * 拦截SmartStorageBackupHelper.isSupported()
     * 原始方法检查当前设备是否支持智能存储备份功能
     * 强制返回true，跳过设备兼容性检查
     */
    private void hookIsSupported(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            var clazz = XposedHelpers.findClass("com.android.settings.backup.SmartStorageBackupHelper", lpparam.classLoader);
            XposedHelpers.findAndHookMethod(clazz, "isSupported", android.content.Context.class, new XC_MethodHook() {
                /**
                 * 智能存储支持性检查前强制返回支持
                 */
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    param.setResult(true);
                }
            });
        } catch (Throwable e) {
            logError("hookIsSupported failed", e);
        }
    }

    /**
     * 拦截SmartStorageController.addDevicePreference()
     * 替换设置页面中智能存储设备的描述文字为自定义文案
     */
    private void hookSmartStorageSummary(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            var clazz = XposedHelpers.findClass("com.android.settings.backup.SmartStorageController", lpparam.classLoader);
            XposedHelpers.findAndHookMethod(clazz, "addDevicePreference", String.class, String.class, new XC_MethodHook() {
                /**
                 * 设备Preference添加完成后替换摘要文字为配置里的描述
                 */
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    try {
                        var controller = param.thisObject;
                        // 通过反射拿到mSmartStorageCategory字段
                        var categoryField = clazz.getDeclaredField("mSmartStorageCategory");
                        categoryField.setAccessible(true);
                        var category = categoryField.get(controller);
                        if (category == null) return;
                        var deviceId = (String) param.args[0];
                        if (deviceId == null) return;
                        var summary = com.zgcwkj.comm.ConfigHelp.getString("device_describe", "");
                        if (summary.isEmpty()) return;
                        // 设置App给设备Preference设的key是smart_storage_title_加设备ID，点号换成下划线
                        var key = "smart_storage_title_" + deviceId.replace(".", "_");
                        var getCount = category.getClass().getMethod("getPreferenceCount");
                        var getPref = category.getClass().getMethod("getPreference", int.class);
                        var count = (int) getCount.invoke(category);
                        for (var i = 0; i < count; i++) {
                            var pref = getPref.invoke(category, i);
                            var prefKey = (String) pref.getClass().getMethod("getKey").invoke(pref);
                            if (key.equals(prefKey)) {
                                pref.getClass().getMethod("setSummary", CharSequence.class).invoke(pref, summary);
                                break;
                            }
                        }
                    } catch (Throwable e) {
                        logError("replace smart storage summary failed", e);
                    }
                }
            });
        } catch (Throwable e) {
            logError("hookSmartStorageSummary failed", e);
        }
    }

    /**
     * 统一记录设置Hook异常
     */
    private static void logError(String message, Throwable e) {
        LogHelp.e(TAG, message + ": " + e.getClass().getSimpleName() + ": " + e.getMessage(), e);
    }
}
