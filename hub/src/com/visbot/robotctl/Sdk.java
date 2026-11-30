package com.visbot.robotctl;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;

import dalvik.system.DexClassLoader;

/**
 * UBTECH SDK 静态入口：在 Application.onCreate 里初始化，失败时支持自动重试自愈。
 *
 * 关键设计：
 * 1. 先把 /data/local/tmp/visbot1.dex 增量复制到应用私有 codeCacheDir（app_data_file）再加载：
 *    小方头 ROM 的 plat_sepolicy 允许 platform_app 对 shell_data_file 做 read/open，但缺少 map
 *    （mmap）权限；拷贝到私有目录后即使在 SELinux Enforcing（RootKeeper 尚未提权）下也能直接加载。
 * 2. 只有 robotContext 成功拿到后才视作就绪；失败时清空状态并记录 lastError，后续 waitReady /
 *    ping 会按节流间隔自动重试，避免一次失败后进程永久卡死。
 */
public final class Sdk {

    public static final String SRC_DEX = "/data/local/tmp/visbot1.dex";
    private static final String LOCAL_DEX_NAME = "visbot1.dex";

    private static volatile Context appContext;
    private static volatile ClassLoader loader;
    private static volatile Object robotContext;
    private static volatile String lastError;
    private static volatile long lastAttemptMs;

    private Sdk() {
    }

    public static synchronized void init(Context app) {
        if (app != null) appContext = app.getApplicationContext();
        if (robotContext != null) return;
        Context ctx = appContext;
        if (ctx == null) {
            lastError = "缺少 Application Context";
            return;
        }
        lastAttemptMs = System.currentTimeMillis();
        try {
            File dexFile = prepareLocalDex(ctx);
            String dexPath = dexFile.getAbsolutePath();
            String optDir = ctx.getCodeCacheDir().getAbsolutePath();
            ClassLoader cl = new DexClassLoader(dexPath, optDir, null, Sdk.class.getClassLoader());
            Class<?> robot = Class.forName("com.ubtrobot.Robot", true, cl);
            robot.getMethod("initialize", Context.class).invoke(null, ctx);
            Object rc = robot.getMethod("globalContext").invoke(null);
            if (rc == null) {
                throw new IllegalStateException("Robot.globalContext() 返回 null");
            }
            loader = cl;
            robotContext = rc;
            lastError = null;
            Log.i(RobotCtl.TAG, "SDK init ok (" + dexPath + "): " + robotContext);
        } catch (Throwable t) {
            loader = null;
            robotContext = null;
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            lastError = cause.getClass().getSimpleName() + ": " + cause.getMessage();
            Log.e(RobotCtl.TAG, "SDK init 失败: " + lastError, t);
        }
    }

    /**
     * 把 /data/local/tmp/visbot1.dex 增量同步到应用私有 codeCacheDir。
     * - 源文件可读且有变化（长度或修改时间不同）→ 原子复制到私有目录；
     * - 源文件不可读但私有副本已存在 → 直接复用私有副本；
     * - 私有副本复制失败 → 回退直接返回源路径。
     */
    private static File prepareLocalDex(Context ctx) {
        File src = new File(SRC_DEX);
        File dir = ctx.getCodeCacheDir();
        if (!dir.exists()) dir.mkdirs();
        File dst = new File(dir, LOCAL_DEX_NAME);

        boolean srcReadable = src.isFile() && src.canRead() && src.length() > 0;
        if (srcReadable) {
            boolean upToDate = dst.isFile()
                    && dst.length() == src.length()
                    && dst.lastModified() == src.lastModified();
            if (!upToDate) {
                File tmp = new File(dir, LOCAL_DEX_NAME + ".tmp");
                try {
                    copyFile(src, tmp);
                    tmp.setLastModified(src.lastModified());
                    if (dst.exists()) dst.delete();
                    if (!tmp.renameTo(dst)) {
                        throw new IOException("renameTo 失败: " + dst.getAbsolutePath());
                    }
                    Log.i(RobotCtl.TAG, "已缓存 SDK dex 到私有目录: " + dst.getAbsolutePath()
                            + " (" + dst.length() + " bytes)");
                } catch (Throwable t) {
                    tmp.delete();
                    Log.w(RobotCtl.TAG, "缓存 SDK dex 失败，回退直接加载源路径: " + t.getMessage());
                }
            }
        }
        if (dst.isFile() && dst.canRead() && dst.length() > 0) {
            return dst;
        }
        return src;
    }

    private static void copyFile(File src, File dst) throws IOException {
        FileInputStream in = null;
        FileOutputStream out = null;
        try {
            in = new FileInputStream(src);
            out = new FileOutputStream(dst);
            byte[] buf = new byte[32768];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.getFD().sync();
        } finally {
            if (out != null) try { out.close(); } catch (IOException ignored) {}
            if (in != null) try { in.close(); } catch (IOException ignored) {}
        }
    }

    /** 未就绪时按最小间隔节流重试初始化，供 ping / 状态轮询 / 命令队列调用 */
    public static boolean tryInitIfNeeded(long minIntervalMs) {
        if (robotContext != null) return true;
        if (appContext == null) return false;
        long now = System.currentTimeMillis();
        if (now - lastAttemptMs >= minIntervalMs) {
            init(appContext);
        }
        return robotContext != null;
    }

    /** 等待 SDK 初始化完成（未就绪期间会自动重试初始化） */
    public static boolean waitReady(long ms) {
        if (robotContext != null) return true;
        long end = System.currentTimeMillis() + ms;
        while (robotContext == null) {
            tryInitIfNeeded(500);
            if (robotContext != null) return true;
            long left = end - System.currentTimeMillis();
            if (left <= 0) break;
            try {
                Thread.sleep(Math.min(100, left));
            } catch (InterruptedException ignored) {
                break;
            }
        }
        return robotContext != null;
    }

    public static ClassLoader loader() {
        return loader;
    }

    public static Object context() {
        return robotContext;
    }

    public static String lastError() {
        return lastError;
    }

    public static Object service(String name) throws Exception {
        if (robotContext == null) {
            tryInitIfNeeded(500);
        }
        if (robotContext == null) {
            String err = lastError != null ? "SDK 未初始化(" + lastError + ")" : "SDK 未初始化";
            throw new IllegalStateException(err);
        }
        Method gs = robotContext.getClass().getMethod("getSystemService", String.class);
        return gs.invoke(robotContext, name);
    }
}
