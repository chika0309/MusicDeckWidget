package com.wellvil.musicdeckwidget;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;

/**
 * 起動時の自動再開が端末の制限で失敗した時の保険。
 * 「タップで音楽を再開」という通知を1回だけ出し、
 * タップで MainActivity (画面側) から再開シーケンスを実行できるようにする。
 * 通知許可が無い場合は何もしない (本体機能は通知なしでも動く)。
 */
public final class ResumeNotifier {

    private static final String CHANNEL_ID = "auto_resume";
    private static final int NOTIFY_ID = 2001;

    private ResumeNotifier() {
    }

    /** 保険通知を出せる状態か (POST_NOTIFICATIONS の許可状態)。診断ログ用 (v0.3.2)。 */
    public static boolean isPermissionGranted(Context ctx) {
        if (ctx == null) return false;
        if (Build.VERSION.SDK_INT < 33) return true; // 32以下は許可の概念がない
        try {
            return ctx.getApplicationContext()
                    .checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * 保険通知を出す。
     * @return 通知を実際に表示したら true (未許可・失敗時は false)。診断ログ用 (v0.3.2)
     */
    public static boolean post(Context ctx) {
        if (ctx == null) return false;
        Context app = ctx.getApplicationContext();
        try {
            if (Build.VERSION.SDK_INT >= 33
                    && app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                return false; // 未許可なら通知は出さない
            }
            NotificationManager nm =
                    (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return false;

            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "音楽の自動再開", NotificationManager.IMPORTANCE_DEFAULT);
            ch.setDescription("起動時に音楽を再開できなかった場合の案内");
            nm.createNotificationChannel(ch);

            Intent intent = new Intent(app, MainActivity.class)
                    .putExtra(MainActivity.EXTRA_AUTO_RESUME, true)
                    .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent pi = PendingIntent.getActivity(app, NOTIFY_ID, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            Notification n = new Notification.Builder(app, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_launcher_music)
                    .setContentTitle("音楽の自動再開")
                    .setContentText("タップで音楽を再開します")
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build();
            nm.notify(NOTIFY_ID, n);
            return true;
        } catch (RuntimeException ignored) {
            // 通知が出せなくても本体機能には影響させない
            return false;
        }
    }
}
