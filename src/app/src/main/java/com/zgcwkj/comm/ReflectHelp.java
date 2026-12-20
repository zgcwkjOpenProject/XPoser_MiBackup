package com.zgcwkj.comm;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 备份应用的方法定位工具
 * 按可读名优先、签名兜底查找，只适合签名唯一的方法
 * returnType传null表示不限返回值，readableName传null表示直接按签名找
 */
public final class ReflectHelp {

    private static final String TAG = "XpMiBackup";
    /**
     * 已提示过的签名歧义，按类名+签名去重，避免每次回调都刷日志
     */
    private static final Set<String> reportedAmbiguous = new HashSet<>();

    /**
     * 工具类不允许实例化
     */
    private ReflectHelp() {
    }

    /**
     * 按可读名或签名查找全部方法，可读名命中时只返回它，否则从当前类向上找第一个命中的类
     */
    public static List<Method> findAll(Class<?> clazz, Class<?> returnType, String readableName, Class<?>... params) {
        var result = new ArrayList<Method>();
        if (readableName != null) {
            for (var current = clazz; current != null; current = current.getSuperclass()) {
                try {
                    var named = current.getDeclaredMethod(readableName, params);
                    if (!named.isSynthetic() && !named.isBridge()
                            && (returnType == null || named.getReturnType() == returnType)) {
                        result.add(named);
                    }
                    return result;
                } catch (NoSuchMethodException ignored) {
                }
            }
        }
        for (var current = clazz; current != null; current = current.getSuperclass()) {
            for (var method : current.getDeclaredMethods()) {
                if (!method.isSynthetic() && !method.isBridge()
                        && (returnType == null || method.getReturnType() == returnType)
                        && Arrays.equals(method.getParameterTypes(), params)) {
                    result.add(method);
                }
            }
            if (!result.isEmpty()) {
                break;
            }
        }
        if (result.size() > 1) {
            warnAmbiguous(clazz, readableName, params, result);
            result.clear();
        }
        return result;
    }

    /**
     * 签名兜底命中多个方法时提示一次，避免调用方拿到不确定的重载
     */
    private static void warnAmbiguous(Class<?> clazz, String readableName, Class<?>[] params, List<Method> methods) {
        var key = clazz.getName() + "#" + readableName + Arrays.toString(params);
        synchronized (reportedAmbiguous) {
            if (!reportedAmbiguous.add(key)) {
                return;
            }
        }
        var matched = new StringBuilder();
        for (var method : methods) {
            if (matched.length() > 0) {
                matched.append(", ");
            }
            matched.append(method.getDeclaringClass().getName()).append('.').append(method.getName());
        }
        LogHelp.w(TAG, "ReflectHelp: ambiguous " + key + " matched " + methods.size() + " methods, refuse to pick one: " + matched);
    }

    /**
     * 取第一个匹配的方法，找不到返回null
     */
    public static Method find(Class<?> clazz, Class<?> returnType, String readableName, Class<?>... params) {
        var methods = findAll(clazz, returnType, readableName, params);
        return methods.isEmpty() ? null : methods.get(0);
    }

    /**
     * 挂上所有匹配签名的方法，返回挂上的数量
     */
    public static int hookAll(Class<?> clazz, Class<?> returnType, String readableName, Class<?>[] params, XC_MethodHook hook) {
        var methods = findAll(clazz, returnType, readableName, params);
        for (var method : methods) {
            XposedBridge.hookMethod(method, hook);
        }
        return methods.size();
    }

    /**
     * 调用第一个匹配的方法，target传Class时按静态调用，找不到或调用失败返回null
     */
    public static Object call(Object target, Class<?> returnType, String readableName, Class<?>[] params, Object... args) {
        if (target == null) {
            return null;
        }
        var classTarget = target instanceof Class;
        var clazz = classTarget ? (Class<?>) target : target.getClass();
        var method = find(clazz, returnType, readableName, params);
        if (method == null) {
            LogHelp.e(TAG, "ReflectHelp.call not found: " + clazz.getName() + "#" + readableName + Arrays.toString(params));
            return null;
        }
        if (classTarget != Modifier.isStatic(method.getModifiers())) {
            LogHelp.e(TAG, "ReflectHelp.call rejected: " + clazz.getName() + "#" + method.getName()
                + (classTarget ? " is not static" : " is static"));
            return null;
        }
        try {
            method.setAccessible(true);
            return method.invoke(classTarget ? null : target, args);
        } catch (Throwable e) {
            logError("ReflectHelp.call failed: " + clazz.getName() + "#" + method.getName(), e);
            return null;
        }
    }

    /**
     * 统一记录反射工具异常
     */
    private static void logError(String message, Throwable e) {
        LogHelp.e(TAG, message, e);
    }
}
