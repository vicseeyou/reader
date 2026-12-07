package com.vicsee.fanqiereader;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.util.List;

/**
 * 把书按章节拼成 txt，落到系统「下载 / 阅读器」目录，方便用文件管理器或数据线拷到电脑。
 * Android 10 起走 MediaStore（不需要存储权限），更低版本直接写公共下载目录。
 */
public final class TxtExport {

    public static final String FOLDER = "阅读器";

    private TxtExport() {
    }

    /** 一个导出目标：Writer 关掉即落盘。 */
    public static final class Target {
        public final Writer writer;
        /** 给用户看的路径，例如「下载/阅读器/书名.txt」。 */
        public final String label;

        Target(Writer writer, String label) {
            this.writer = writer;
            this.label = label;
        }

        public void finish() throws Exception {
            writer.flush();
            writer.close();
        }

        public void abort() {
            try {
                writer.close();
            } catch (Exception ignored) {
            }
        }
    }

    public static Target open(Context ctx, String fileName) throws Exception {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver res = ctx.getContentResolver();
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
            v.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER);
            Uri uri = res.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new Exception("无法在下载目录创建文件");
            OutputStream os = res.openOutputStream(uri);
            if (os == null) throw new Exception("无法写入下载目录");
            return new Target(new OutputStreamWriter(os, "UTF-8"),
                    "下载/" + FOLDER + "/" + fileName);
        }
        File dir = new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS), FOLDER);
        if (!dir.exists() && !dir.mkdirs()) throw new Exception("无法创建目录：" + dir);
        File f = new File(dir, fileName);
        int n = 2;
        while (f.exists()) {
            f = new File(dir, withIndex(fileName, n++));
        }
        return new Target(new OutputStreamWriter(new FileOutputStream(f), "UTF-8"),
                "下载/" + FOLDER + "/" + f.getName());
    }

    private static String withIndex(String fileName, int n) {
        if (fileName.toLowerCase().endsWith(".txt")) {
            return fileName.substring(0, fileName.length() - 4) + " (" + n + ").txt";
        }
        return fileName + " (" + n + ")";
    }

    /** 去掉文件名里不能用的字符，并限制长度。 */
    public static String fileName(String bookName) {
        String s = bookName == null ? "" : bookName.trim();
        s = s.replaceAll("[\\\\/:*?\"<>|\\r\\n\\t]", "_");
        s = s.replaceAll("\\s+", " ").trim();
        if (s.length() > 80) s = s.substring(0, 80).trim();
        if (s.isEmpty()) s = "未命名";
        return s + ".txt";
    }

    /** 同一批导出里书名会重复（同名不同源），这里加序号区分。 */
    public static String uniqueName(String fileName, List<String> used) {
        if (used == null || !used.contains(fileName)) return fileName;
        String base = fileName;
        if (base.toLowerCase().endsWith(".txt")) {
            base = base.substring(0, base.length() - 4);
        }
        int n = 2;
        String out = base + " (" + n + ").txt";
        while (used.contains(out)) {
            n++;
            out = base + " (" + n + ").txt";
        }
        return out;
    }
}
