package com.wellvil.musicdeckwidget;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 端末の起動完了を受けて、電源が切れる前に再生中だった音楽の再開を試みる。
 * - 「起動時の自動再開」が ON の時だけ
 * - 保存状態が「再生中」で、保存から12時間以内の時だけ
 * - 一時停止して終わった場合は何もしない
 * 実際の起動→再生は LaunchPlayHelper が行い、失敗したら通知で保険をかける。
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !"android.intent.action.QUICKBOOT_POWERON".equals(action)) {
            return;
        }
        final Context app = context.getApplicationContext();
        if (!MusicSettings.isBootResumeEnabled(app)) return;
        // 再開候補の判定は v0.3.6 から resumeCandidatePkg に一本化。
        // 起動直後に一時停止セッションが保存状態を上書きした場合も救済する。
        final String candidate = MusicSettings.resumeCandidatePkg(app);
        if (candidate == null) {
            // 試行しなかった理由も診断ログに残す (v0.3.2)
            String reason;
            if (MusicSettings.getLastSavedAt(app) <= 0) {
                reason = "再生していた記録がなかった";
            } else if (!MusicSettings.wasLastPlaying(app)) {
                reason = "一時停止で終わっていた";
            } else {
                reason = "再生の記録が古すぎた (12時間を超えていた)";
            }
            ResumeLog.recordSkip(app, ResumeLog.ROUTE_BOOT, "", reason);
            return;
        }

        // リスナーサービス接続時の保険用に保留フラグを立てる
        MusicSettings.setPendingResume(app);
        // アプリを開いた時の再開用マーカーも立てる (v0.3.3)。
        // 裏側の試行 (ここ + リスナー接続時) が端末のバックグラウンド起動制限で
        // すべて失敗しても、ユーザーがアプリを開いた時点でフォアグラウンドから
        // もう一度試せるよう、MainActivity が消費するまで残す。
        MusicSettings.setOpenResumePending(app);

        // 再開先: 再開候補のアプリ。対象外アプリの記録 (v0.2.2 より前の保存分など) や
        // 起動できない場合は弾いて、既定アプリにフォールバックする
        String target = candidate;
        if (!MusicSettings.isTargetPkg(app, target)
                || !LaunchPlayHelper.isLaunchable(app, target)) {
            target = MusicSettings.getDefaultPkg(app);
        }
        if (target == null || target.isEmpty()) {
            ResumeLog.recordSkip(app, ResumeLog.ROUTE_BOOT, "",
                    "再開先のアプリが決まらなかった");
            return;
        }

        final PendingResult pending = goAsync();
        final AtomicBoolean finished = new AtomicBoolean(false);
        Runnable finish = () -> {
            if (finished.compareAndSet(false, true) && pending != null) {
                pending.finish();
            }
        };
        // シーケンスが長引いてもレシーバーを抱え込まないための保険。
        // v0.3.1 で起動時再開のポーリング上限を約60秒に延長したため、
        // finish の遅延もそれに合わせて 75 秒に延ばす
        // (シーケンス自体は専用スレッドで動き続ける)。
        new Handler(Looper.getMainLooper()).postDelayed(finish, 75_000);
        LaunchPlayHelper.startSequence(app, target, true, finish,
                LaunchPlayHelper.POLL_TIMEOUT_BOOT_MS,
                ResumeLog.beginAttempt(app, ResumeLog.ROUTE_BOOT));
    }
}
