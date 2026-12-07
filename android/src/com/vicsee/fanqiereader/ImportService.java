package com.vicsee.fanqiereader;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

/**
 * 导入期间把进程保持在前台，并显示进度通知。
 * 真正的抓取 / 写文件仍在 MainActivity 的后台线程里做，这里只负责“不被系统回收”。
 */
public class ImportService extends Service {

    private static final String CHANNEL_ID = "import_progress";
    private static final int NOTIFY_ID = 7301;
    private static final int DONE_ID = 7302;

    /** 导入线程是否还在跑（Activity 重建 / 回到首页时用来避免重复启动）。 */
    private static volatile boolean running;

    public static boolean isRunning() {
        return running;
    }

    public static void start(Context c, String title) {
        Intent i = new Intent(c, ImportService.class);
        i.putExtra("title", title == null ? "小说" : title);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
        else c.startService(i);
    }

    /**
     * 更新导入通知。多本同时导入时标题显示「正在导入 N 本」，
     * 正文显示当前这本书的进度。
     */
    public static void update(Context c, String title, int done, int total,
                              int runningCount) {
        NotificationManager nm =
                (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        String head = runningCount > 1
                ? "正在导入 " + runningCount + " 本"
                : "正在导入《" + title + "》";
        nm.notify(NOTIFY_ID, build(c, head,
                progressText(done, total), true, android.R.drawable.stat_sys_download));
    }

    public static void stop(Context c) {
        try {
            c.stopService(new Intent(c, ImportService.class));
        } catch (Exception ignored) {
        }
        NotificationManager nm =
                (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(NOTIFY_ID);
    }

    /** 应用不在前台时，用普通通知告诉用户导入结果。 */
    public static void notifyDone(Context c, String message) {
        NotificationManager nm =
                (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        nm.cancel(NOTIFY_ID);
        nm.notify(DONE_ID, build(c, "阅读器", message, false,
                android.R.drawable.stat_sys_download_done));
    }

    private static String progressText(int done, int total) {
        if (total <= 0) return "正在准备…";
        return "已完成 " + done + " / " + total + " 章";
    }

    private static Notification build(Context c, String title, String text,
                                      boolean ongoing, int icon) {
        ensureChannel(c);
        Intent open = c.getPackageManager().getLaunchIntentForPackage(c.getPackageName());
        PendingIntent pi = null;
        if (open != null) {
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            pi = PendingIntent.getActivity(c, 0, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        }
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(c, CHANNEL_ID);
        } else {
            b = new Notification.Builder(c);
        }
        b.setSmallIcon(icon)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(ongoing)
                .setAutoCancel(!ongoing)
                .setShowWhen(false);
        if (pi != null) b.setContentIntent(pi);
        if (!ongoing) b.setStyle(new Notification.BigTextStyle().bigText(text));
        return b.build();
    }

    private static void ensureChannel(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm =
                (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "导入进度",
                NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("显示小说导入进度");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String title = intent == null ? null : intent.getStringExtra("title");
        if (title == null || title.isEmpty()) title = "小说";
        running = true;
        startForeground(NOTIFY_ID, build(this, "正在导入《" + title + "》",
                "正在准备…", true, android.R.drawable.stat_sys_download));
        return START_NOT_STICKY;
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }

    @Override public void onDestroy() {
        running = false;
        stopForeground(true);
        super.onDestroy();
    }
}
