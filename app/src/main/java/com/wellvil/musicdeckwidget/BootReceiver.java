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
 * - 再開候補がある時だけ (判定は MusicSettings.resumeCandidatePkgForBoot。
 *   前セッションのスナップショットで「電源を切る前は再生中だったか」を
 *   壁時計に依存せず判定する。v0.4.6 から起動検出は boot_seq ベース)
 * - 一時停止して終わった場合は何もしない
 * - 評価は1起動につき1回だけ (BOOT_COMPLETED と QUICKBOOT_POWERON の
 *   両方で発火しても、2回目は静かに return する。ただし v0.4.7 からは、
 *   重複時でも再開候補があれば保険マーカーだけは立ててから return する)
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
        // まず起動検出を行い、前セッションの最終状態をスナップショットに
        // 取り込む (v0.4.6)。この起動で最初の保存より先に評価が走っても、
        // 前セッションの状態で判定できるようにするため。
        MusicSettings.ensureSnapshotForNewBoot(app);
        // v0.5.3: この時点で画面が消えていれば「画面なしで始まった起動」
        // として記録する。リモートエンジンスタートでは端末だけ先に起動し、
        // ナビ画面 (音声の出力先) が後からつくことがあり、その場合は
        // 画面がついた時点で再開をやり直す (MediaListenerService 側)。
        MusicSettings.markHeadlessBootIfScreenOff(app);
        // 起動時評価は1起動につき1回だけ (v0.4.5、v0.4.6 で boot_seq 化)。
        // BOOT_COMPLETED と QUICKBOOT_POWERON の両方で発火するため、そのままだと
        // 再開ログが2件並ぶ (2026-12-25 実機)。評価済みなら
        // ログも残さず静かに return する。
        // (MainActivity の「アプリを開いた時の再開」はこの記録とは無関係に動く)
        if (MusicSettings.isBootEvaluationDuplicate(app)) {
            // v0.4.7: 重複発火で起動試行を見送る場合でも、再開候補があれば
            // 保険マーカー (保留フラグ + アプリを開いた時の再開マーカー) だけは
            // 立ててから return する。最初の評価が候補なしで終わっていたり、
            // 別の再開処理と競合して起動試行が届かなかったりした場合でも、
            // アプリを開いた時の再開経路が確実に働くようにするため。
            // 判定は消費しない版 (resumeCandidatePkg) を使い、スナップショットの
            // 消費やログ記録は行わない (二重記録を避ける)。
            if (MusicSettings.isBootResumeEnabled(app)
                    && MusicSettings.resumeCandidatePkg(app) != null) {
                MusicSettings.setPendingResume(app);
                MusicSettings.setOpenResumePending(app);
            }
            return;
        }
        MusicSettings.markBootEvaluated(app);
        if (!MusicSettings.isBootResumeEnabled(app)) return;
        // 再開候補の判定は MusicSettings に一本化 (v0.4.6 で boot_seq ベース)。
        // 起動直後に一時停止セッションが保存状態を上書きした場合も、
        // 前セッションのスナップショットから救済する。
        // BootReceiver 経路ではスナップショットの消費もここで行う。
        final String candidate = MusicSettings.resumeCandidatePkgForBoot(app);
        if (candidate == null) {
            // 試行しなかった理由も診断ログに残す (v0.3.2)。
            // v0.4.5: 前セッションのスナップショットも含めて実態に合わせる。
            // 現在の保存状態が起動直後の上書きで「一時停止」でも、スナップショットが
            // 「再生中」なら理由は一時停止ではなく鮮度切れ側になる。
            String reason;
            boolean hasCurrent = MusicSettings.getLastSavedAt(app) > 0;
            boolean hasPrev = MusicSettings.hasPrevBootState(app);
            long nowMs = System.currentTimeMillis();
            // 「再生中だったのに鮮度切れで見送った」ケースの切り分け。
            // 現在の保存状態が再生中で鮮度外れの場合と、スナップショットが
            // 再生中で12時間を超えていた場合 (時計が整合している場合のみ判定できる)。
            boolean currentStale = MusicSettings.wasLastPlaying(app) && hasCurrent
                    && nowMs - MusicSettings.getLastSavedAt(app)
                            > MusicSettings.LAST_STATE_FRESH_MS;
            long prevSavedAt = MusicSettings.getPrevBootSavedAt(app);
            boolean prevStale = hasPrev && MusicSettings.wasPrevBootPlaying(app)
                    && prevSavedAt > 0 && prevSavedAt <= nowMs
                    && nowMs - prevSavedAt > MusicSettings.LAST_STATE_FRESH_MS;
            boolean playingButStale = currentStale || prevStale;
            if (!hasCurrent && !hasPrev) {
                reason = "再生していた記録がなかった";
            } else if (playingButStale) {
                reason = "再生の記録が古すぎた (12時間を超えていた)";
            } else {
                reason = "一時停止で終わっていた";
            }
            ResumeLog.recordSkip(app, ResumeLog.ROUTE_BOOT, "", reason);
            return;
        }

        // リスナーサービス接続時の保険用に保留フラグを立てる。
        // v0.4.7: この2つのマーカーは startSequence より前に立てるのが大事。
        // 別の再開処理が実行中で起動試行が見送られた ("別の再開処理が
        // 実行中だった") 場合でも、マーカーが残っていれば後からアプリを
        // 開いた時に再開できる。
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
        // v0.4.9 で再開シーケンスが「再生確認型」になり、監視上限が
        // 約180秒になったため、finish の遅延もそれに合わせて 200 秒に延ばす
        // (シーケンス自体は専用スレッドで動き続ける)。
        new Handler(Looper.getMainLooper()).postDelayed(finish, 200_000);
        LaunchPlayHelper.startSequence(app, target, true, finish,
                LaunchPlayHelper.CONFIRM_TIMEOUT_MS,
                ResumeLog.beginAttempt(app, ResumeLog.ROUTE_BOOT));
    }
}
