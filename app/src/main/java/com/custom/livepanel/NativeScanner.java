package com.custom.livepanel;

import android.content.Context;
import android.os.Build;
import android.os.Process;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class NativeScanner {

    public static volatile String apkHint = null;
    private static volatile boolean loaded = false;
    private static volatile String lastError = "not loaded";

    private NativeScanner() {
    }

    public static native int scanNumber(String value, int type, boolean refine);

    public static native long[] getResults(int limit);

    public static native int getResultCount();

    public static native String readValue(long addr, int type);

    public static native boolean writeAndFreeze(long addr, String value, int type, boolean freeze);

    public static native void unfreeze(long addr);

    public static native void clearResults();

    public static native String[] getFrozen();

    public static String getLastError() {
        return lastError;
    }

    public static boolean isLoaded() {
        return loaded;
    }

    private static List<String> candidateApks(Context ctx) {
        LinkedHashSet<String> set = new LinkedHashSet<String>();
        String hint = apkHint;
        if (hint != null && hint.length() > 0) set.add(hint);
        try {
            String desc = String.valueOf(NativeScanner.class.getClassLoader());
            Matcher m = Pattern.compile("zip file \"([^\"]+)\"").matcher(desc);
            while (m.find()) set.add(m.group(1));
        } catch (Throwable ignored) {
        }
        try {
            set.add(ctx.getPackageManager().getApplicationInfo("com.custom.livepanel", 0).sourceDir);
        } catch (Throwable ignored) {
        }
        return new ArrayList<String>(set);
    }

    private static List<String> abiOrder() {
        boolean is64 = Process.is64Bit();
        LinkedHashSet<String> set = new LinkedHashSet<String>();
        for (String abi : Build.SUPPORTED_ABIS) {
            if (abi.contains("64") == is64) set.add(abi);
        }
        set.add(is64 ? "arm64-v8a" : "armeabi-v7a");
        return new ArrayList<String>(set);
    }

    private static boolean tryLoadFrom(Context ctx, String apkPath) throws IOException {
        File apk = new File(apkPath);
        if (!apk.isFile()) return false;
        try (ZipFile zf = new ZipFile(apk)) {
            for (String abi : abiOrder()) {
                ZipEntry e = zf.getEntry("lib/" + abi + "/libmemscan.so");
                if (e == null) continue;
                File dir = ctx.getCacheDir();
                File out = new File(dir, "memscan_" + abi + "_" + apk.length() + "_" + apk.lastModified() + ".so");
                if (!out.isFile() || out.length() != e.getSize()) {
                    File tmp = new File(dir, out.getName() + "." + Process.myPid() + ".tmp");
                    try (InputStream in = zf.getInputStream(e); OutputStream os = new FileOutputStream(tmp)) {
                        byte[] buf = new byte[16384];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            os.write(buf, 0, n);
                        }
                        os.flush();
                    }
                    if (out.exists()) out.delete();
                    if (!tmp.renameTo(out)) throw new IOException("rename failed: " + out);
                    out.setReadOnly();
                }
                System.load(out.getAbsolutePath());
                return true;
            }
        }
        return false;
    }

    public static synchronized boolean loadNative(Context ctx) {
        if (loaded) return true;
        StringBuilder err = new StringBuilder();
        for (String apk : candidateApks(ctx)) {
            try {
                if (tryLoadFrom(ctx, apk)) {
                    loaded = true;
                    lastError = "";
                    return true;
                }
                err.append("no lib in ").append(apk).append("; ");
            } catch (Throwable t) {
                err.append(apk).append(": ").append(t).append("; ");
            }
        }
        if (err.length() == 0) err.append("module APK path not found");
        lastError = err.toString();
        return false;
    }
}
