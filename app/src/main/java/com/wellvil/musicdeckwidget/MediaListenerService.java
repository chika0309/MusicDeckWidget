package com.wellvil.musicdeckwidget;

import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

/**
 * 通知アクセスを受けるためのリスナーサービス。
 * 通知そのものは読まず、メディアセッション監視の起点として使う
 * (MediaSessionManager.getActiveSessions はこのサービスの許可が前提)。
 */
public class MediaListenerService extends NotificationListenerService {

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
                // 起動時再開の経路なので、延長した上限 (約60秒) で再試行する (v0.3.1)
                LaunchPlayHelper.startSequence(this, target, true, null,
                        LaunchPlayHelper.POLL_TIMEOUT_BOOT_MS,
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
