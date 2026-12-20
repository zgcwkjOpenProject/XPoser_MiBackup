package com.zgcwkj.comm;

import java.util.HashSet;
import java.util.Set;

/**
 * 小米备份进度回调分发与参数兜底工具
 */
public final class ProgressCallbackHelp {

    private static final String TAG = "XpMiBackup";
    /**
     * DFS SDK的进度回调接口，模块按接口上声明的方法名回调
     */
    private static final String LISTENER_CLASS = "com.xiaomi.dist.file.client.common.IFileOperationProgressListener";
    /**
     * 已提示过的回调异常，按回调类型去重，避免进度事件持续刷日志
     */
    private static final Set<String> reportedMissing = new HashSet<>();

    /**
     * 工具类不允许实例化
     */
    private ProgressCallbackHelp() {
    }

    /**
     * 按接口方法名回调，方法缺失和调用失败都只提示一次
     */
    private static void invoke(Object listener, String method, Class<?>[] params, Object... args) {
        var listenerName = listener.getClass().getName();
        try {
            var clazz = Class.forName(LISTENER_CLASS, false, listener.getClass().getClassLoader());
            clazz.getMethod(method, params).invoke(listener, args);
        } catch (ClassNotFoundException | NoSuchMethodException e) {
            reportOnce(method + ":missing:" + listenerName, "progress callback method not found: " + method + " on " + listenerName, e);
        } catch (Throwable e) {
            reportOnce(method + ":failed:" + listenerName, "progress callback failed: " + method + " on " + listenerName, e);
        }
    }

    /**
     * 同一个问题只记一条日志
     */
    private static void reportOnce(String key, String message, Throwable e) {
        synchronized (reportedMissing) {
            if (!reportedMissing.add(key)) {
                return;
            }
        }
        LogHelp.e(TAG, message, e);
    }

    /**
     * 把可能为空的字符串转成空字符串
     */
    private static String safeString(String value) {
        // 原生NASTransferService会直接对回调里的String调用isEmpty，传null会导致备份进程崩溃
        return value == null ? "" : value;
    }

    /**
     * 通知小米DFS进度回调开始
     */
    public static void notifyStart(Object listener, String taskId) {
        if (listener == null) {
            return;
        }
        invoke(listener, "Y0", new Class[]{String.class}, safeString(taskId));
    }

    /**
     * 通知小米DFS进度回调进度
     */
    public static void notifyProgress(Object listener, String taskId, long current, long total) {
        if (listener == null) {
            return;
        }
        invoke(listener, "D0", new Class[]{String.class, long.class, long.class}, safeString(taskId), current, total);
    }

    /**
     * 通知小米DFS进度回调结束
     */
    public static void notifyFinish(Object listener, String taskId, int code, String msg) {
        if (listener == null) {
            return;
        }
        invoke(listener, "l0", new Class[]{String.class, int.class, String.class}, safeString(taskId), code, safeString(msg));
    }
}
