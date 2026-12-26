package com.wellvil.musicdeckwidget;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

/**
 * 通知アクセスを受けるためのリスナーサービス。
 * 通知そのものは読まず、メディアセッション監視の起点として使う
 * (MediaSessionManager.getActiveSessions はこのサービスの許可が前提)。
 *
 * v0.4.6: 生存確認ハートビートも担う。サービス生成時から 60 秒ごとに
 * MusicSettings.recordHeartbeat で last_alive_at を更新し、サービス
 * 停止時に解除する。「電源断直前の一時停止」を再生扱いにする判定
 * (MusicSettings の powerCutCandidate) の材料になる。
 *
 * v0.4.6: あわせて AUDIO_BECOMING_NOISY (音声出力が抜けた通知) の
 * レシーバーを登録し、受信時刻を MusicSettings.recordNoisy で記録する。
 * エンジンオフで車側ディスプレイ (出力先) が止まった時にプレーヤーが
 * 自動一時停止した証拠になり、電源断判定の一次信号になる。
 */
public class MediaListenerService extends NotificationListenerService {

    /** 生存確認ハートビートの間隔。 */
    private static final long HEARTBEAT_INTERVAL_MS = 60_000;

    private final Handler heartbeatHandler = new Handler(Looper.getMainLooper());
    private final Runnable heartbeatRunnable = new Runnable() {
        @Override
        public void run() {
            MusicSettings.recordHeartbeat(MediaListenerService.this);
            heartbeatHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS);
        }
    };

    /** 音声出力が抜けた通知を受けたら受信時刻を記録する。 */
    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent != null
                    && AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                MusicSettings.recordNoisy(MediaListenerService.this);
            }
        }
    };
    private boolean noisyRegistered = false;

    @Override
    public void onCreate() {
        super.onCreate();
        heartbeatHandler.post(heartbeatRunnable);
        IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(noisyReceiver, filter);
        }
        noisyRegistered = true;
    }

    @Override
    public void onDestroy() {
        heartbeatHandler.removeCallbacks(heartbeatRunnable);
        if (noisyRegistered) {
            try {
                unregisterReceiver(noisyReceiver);
            } catch (RuntimeException ignored) {
                // 二重解除などは無視する
            }
            noisyRegistered = false;
        }
        super.onDestroy();
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        MediaHub.attach(this);
        // 起動時自動再開の保険: BootReceiver が立てた保留が新しく、
        // 再生中だった記録が残っていれば、ここでも再開シーケンスを試みる
        // (BootReceiver 側の実行と重なった場合は LaunchPlayHelper の同時実行ガードが防ぐ)
        String resumeCandidate = MusicSettings.resumeCandidatePkg(this);
        if (MusicSettings.isBootResumeEnabled(this)
                && resumeCandidate != null
                && MusicSettings.consumePendingResume(this)) {
            String target = resumeCandidate;
            if (!MusicSettings.isTargetPkg(this, target)
                    || !LaunchPlayHelper.isLaunchable(this, target)) {
                target = MusicSettings.getDefaultPkg(this);
            }
            if (target != null && !target.isEmpty()) {
                // 起動時再開の経路なので、再生確認型シーケンスを延長した
                // 上限 (約180秒) で実行する (v0.4.9)
                LaunchPlayHelper.startSequence(this, target, true, null,
                        LaunchPlayHelper.CONFIRM_TIMEOUT_MS,
                        ResumeLog.beginAttempt(this, ResumeLog.ROUTE_LISTENER));
            } else {
                // 試行しなかった理由も診断ログに残す (v0.3.2)
                ResumeLog.recordSkip(this, ResumeLog.ROUTE_LISTENER, "",
                        "再開先のアプリが決まらなかった");
            }
        }
    }

    @Override
    public void onListenerDisconnected() {
        super.onListenerDisconnected();
        MediaHub.detach(this);
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        // 通知は読まない。メディア系アプリの状態変化の保険としてセッション再確認だけ行う
        MediaHub.refreshSessions(this);
    }
}
