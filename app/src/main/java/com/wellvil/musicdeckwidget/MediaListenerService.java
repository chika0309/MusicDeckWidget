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
 *
 * v0.5.3: 「画面がついた時」の再開を追加。リモートエンジンスタートでは
 * AI BOX が先に起動してナビ画面 (音声の出力先) は10分近く後から
 * 起動することがある (2026-12-30 ユーザー報告。同日 23:34 の試行は
 * 出力先が無い状態で走ってエラーで失敗した)。起動時に画面が消えて
 * いた起動 (MusicSettings の headless 記録) に限り、ACTION_SCREEN_ON
 * とハートビートでの画面オン遷移を検知して、再開を1回だけやり直す。
 */
public class MediaListenerService extends NotificationListenerService {

    /** 生存確認ハートビートの間隔。 */
    private static final long HEARTBEAT_INTERVAL_MS = 60_000;

    private final Handler heartbeatHandler = new Handler(Looper.getMainLooper());
    private final Runnable heartbeatRunnable = new Runnable() {
        @Override
        public void run() {
            MusicSettings.recordHeartbeat(MediaListenerService.this);
            // v0.5.5: アップデート確認をハートビートに相乗り (間隔制限つき)
            UpdateChecker.maybeCheckAsync(MediaListenerService.this);
            // v0.5.3: 画面のオフ→オン遷移をハートビートでも拾う
            // (ACTION_SCREEN_ON が届かない端末・タイミングへの保険)。
            boolean nowOn = MusicSettings.isScreenOn(MediaListenerService.this);
            if (lastInteractive != null && !lastInteractive && nowOn) {
                maybeScreenOnResume();
            }
            lastInteractive = nowOn;
            heartbeatHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS);
        }
    };
    /** ハートビートで観測した前回の画面オン状態 (v0.5.3)。 */
    private Boolean lastInteractive = null;

    /** 画面がついた通知を受けたら、条件を満たす場合だけ再開をやり直す (v0.5.3)。 */
    private final BroadcastReceiver screenOnReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent != null && Intent.ACTION_SCREEN_ON.equals(intent.getAction())) {
                maybeScreenOnResume();
            }
        }
    };
    private boolean screenOnRegistered = false;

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
        // v0.5.3: 画面がついた通知 (マニフェスト登録では受け取れないため実行時登録)
        IntentFilter screenFilter = new IntentFilter(Intent.ACTION_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(screenOnReceiver, screenFilter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(screenOnReceiver, screenFilter);
        }
        screenOnRegistered = true;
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
        if (screenOnRegistered) {
            try {
                unregisterReceiver(screenOnReceiver);
            } catch (RuntimeException ignored) {
                // 二重解除などは無視する
            }
            screenOnRegistered = false;
        }
        super.onDestroy();
    }

    /**
     * 「画面がついた時」の再開 (v0.5.3)。
     * 今回の起動が「画面なしで始まった起動」として記録されている
     * 場合に限り (通常の始動では画面が最初からついているので発動
     * しない)、画面がついた時点で起動時再開を1回だけやり直す。
     * 再開候補の判定は通常の経路と同じ resumeCandidatePkg を使う。
     * 他の対象アプリが既に再生を始めていたら邪魔をしない。
     *
     * v0.5.9: 評価は1起動1回で、結果 (開始したか、どの条件で
     * 止まったか) を必ず再開ログに残す。v0.5.8 までは再開マーカー
     * の残存を条件に含め、満たさない場合は無言で止まっていたため、
     * リモート始動の実機 (2027-01-02) で「画面がついた時」の記録が
     * 1件も残らず、発動しなかった理由を切り分けられなかった。
     * 接続時の試行が失敗済みでも、候補があればここで1回試す。
     */
    private void maybeScreenOnResume() {
        Context app = getApplicationContext();
        if (!MusicSettings.isHeadlessBoot(app)) return;
        if (!MusicSettings.tryConsumeScreenResume(app)) return;
        if (!MusicSettings.isBootResumeEnabled(app)) {
            ResumeLog.recordSkip(app, ResumeLog.ROUTE_SCREEN_ON, "",
                    "起動時の自動再開がオフだった");
            return;
        }
        String candidate = MusicSettings.resumeCandidatePkg(app);
        if (candidate == null) {
            ResumeLog.recordSkip(app, ResumeLog.ROUTE_SCREEN_ON, "",
                    MusicSettings.hasOpenResumePending(app)
                            ? "再開候補がなかった"
                            : "再開候補がなく、再開マーカーも残っていなかった");
            return;
        }
        MediaHub.attach(app);
        if (MediaHub.anyTargetSessionPlaying(app, candidate)) {
            ResumeLog.recordSkip(app, ResumeLog.ROUTE_SCREEN_ON, candidate,
                    "他の音楽が再生を始めていた");
            return;
        }
        String target = candidate;
        if (!MusicSettings.isTargetPkg(app, target)
                || !LaunchPlayHelper.isLaunchable(app, target)) {
            target = MusicSettings.getDefaultPkg(app);
        }
        if (target == null || target.isEmpty()) {
            ResumeLog.recordSkip(app, ResumeLog.ROUTE_SCREEN_ON, "",
                    "再開先のアプリが決まらなかった");
            return;
        }
        LaunchPlayHelper.startSequence(app, target, true, null,
                LaunchPlayHelper.CONFIRM_TIMEOUT_MS,
                ResumeLog.beginAttempt(app, ResumeLog.ROUTE_SCREEN_ON));
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        MediaHub.attach(this);
        // v0.5.3: 接続時点で画面が消えていれば「画面なしで始まった起動」
        // として記録する (BootReceiver 側でも記録するが、発火順序に
        // 依存しないよう両方で記録する)。
        MusicSettings.markHeadlessBootIfScreenOff(this);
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
                // v0.5.3: 「画面がついた時」の再開と「アプリを開いた時」の
                // 再開の前提になるマーカーを、こちらでも立てておく
                // (BootReceiver が立てているはずだが、保険として)。
                MusicSettings.setOpenResumePending(this);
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
