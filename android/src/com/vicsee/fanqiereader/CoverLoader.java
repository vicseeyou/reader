package com.vicsee.fanqiereader;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.widget.ImageView;

import java.io.File;
import java.io.FileOutputStream;
import java.net.URL;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 书架封面：内存 + 本地文件两层缓存，后台下载，按书号复用。
 * 封面地址可能带过期签名，所以下载后只认本地文件，不再回源。
 */
public final class CoverLoader {

    private static final int MAX_BYTES = 6 * 1024 * 1024;
    private static final int REQ_W = 180;
    private static final int REQ_H = 240;

    private static final LruCache<String, Bitmap> MEM =
            new LruCache<String, Bitmap>((int) (Runtime.getRuntime().maxMemory() / 16)) {
                @Override protected int sizeOf(String key, Bitmap value) {
                    return value.getByteCount();
                }
            };
    private static final ExecutorService POOL = Executors.newFixedThreadPool(3);
    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static final Set<String> LOADING =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    private CoverLoader() {
    }

    /** key 用书号；url 为空时只尝试本地缓存。 */
    public static void bind(final Context ctx, final String key, final String url,
                            final ImageView view) {
        if (key == null || view == null) return;
        view.setTag(key);
        Bitmap mem = MEM.get(key);
        if (mem != null) {
            view.setImageBitmap(mem);
            view.setVisibility(android.view.View.VISIBLE);
            return;
        }
        final File file = file(ctx, key);
        if (file.exists()) {
            decodeAsync(file, key, view);
            return;
        }
        if (url == null || url.trim().isEmpty()) return;
        if (!LOADING.add(key)) return;
        POOL.execute(new Runnable() {
            @Override public void run() {
                try {
                    byte[] raw = Http.getBytes(url.trim(), headersFor(url.trim()));
                    if (raw == null || raw.length == 0 || raw.length > MAX_BYTES) return;
                    File dir = file.getParentFile();
                    if (dir != null && !dir.exists()) dir.mkdirs();
                    FileOutputStream out = new FileOutputStream(file);
                    try {
                        out.write(raw);
                    } finally {
                        out.close();
                    }
                    final Bitmap bmp = decode(file);
                    if (bmp == null) {
                        file.delete();
                        return;
                    }
                    MEM.put(key, bmp);
                    UI.post(new Runnable() {
                        @Override public void run() {
                            if (key.equals(view.getTag())) {
                                view.setImageBitmap(bmp);
                                view.setVisibility(android.view.View.VISIBLE);
                            }
                        }
                    });
                } catch (Exception ignored) {
                    // 封面失败不打扰阅读，保留首字占位
                } finally {
                    LOADING.remove(key);
                }
            }
        });
    }

    private static void decodeAsync(final File file, final String key, final ImageView view) {
        POOL.execute(new Runnable() {
            @Override public void run() {
                try {
                    final Bitmap bmp = decode(file);
                    if (bmp == null) {
                        file.delete();
                        return;
                    }
                    MEM.put(key, bmp);
                    UI.post(new Runnable() {
                        @Override public void run() {
                            if (key.equals(view.getTag())) {
                                view.setImageBitmap(bmp);
                                view.setVisibility(android.view.View.VISIBLE);
                            }
                        }
                    });
                } catch (Exception ignored) {
                }
            }
        });
    }

    private static File file(Context ctx, String key) {
        File dir = new File(ctx.getCacheDir(), "covers");
        return new File(dir, Http.md5(key) + ".img");
    }

    private static Map<String, String> headersFor(String url) {
        Map<String, String> h = new HashMap<>();
        try {
            URL u = new URL(url);
            h.put("Referer", u.getProtocol() + "://" + u.getHost() + "/");
        } catch (Exception ignored) {
        }
        return h;
    }

    private static Bitmap decode(File f) {
        try {
            BitmapFactory.Options probe = new BitmapFactory.Options();
            probe.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getAbsolutePath(), probe);
            int sample = 1;
            while (probe.outWidth / sample > REQ_W * 2
                    && probe.outHeight / sample > REQ_H * 2) {
                sample *= 2;
            }
            BitmapFactory.Options opt = new BitmapFactory.Options();
            opt.inSampleSize = sample;
            return BitmapFactory.decodeFile(f.getAbsolutePath(), opt);
        } catch (Exception e) {
            return null;
        }
    }
}
