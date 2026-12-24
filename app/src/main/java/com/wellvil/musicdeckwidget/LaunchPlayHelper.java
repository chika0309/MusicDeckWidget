package com.wellvil.musicdeckwidget;

import android.content.Context;
import android.content.Intent;
import android.media.session.MediaController;
import android.media.session.PlaybackState;
import android.os.SystemClock;

/**
 * 「対象アプリを起動 → セッションが現れるまで待つ → 再生を送る」シーケンス。
 * ウィジェットのレシーバーから直接長時間処理をしないよう、専用スレッドで実行する。
 * 呼び出し元は MediaListenerService / BootReceiver / MainActivity を想定。
 */
public final class LaunchPlayHelper {

    /** セッション出現を待つ上限 (通常の手動シーケンス、約12秒)。 */
    public static final long POLL_TIMEOUT_MS = 12_000;
    /** 起動時再開用の延長した上限 (約60秒、v0.3.1)。起動直後は通知リスナーの
     *  接続や対象アプリの起動が遅れるため、長めに待つ。 */
    public static final long POLL_TIMEOUT_BOOT_MS = 60_000;
    private static final long POLL_INTERVAL_MS = 1_000;
    /** 同時実行ガードが残り続ける上限の既定値。実際の上限は実行ごとに
     *  「ポーリング上限 + 余裕」で決める (延長シーケンス中も二重実行を防ぐため)。 */
    private static final long RUN_GUARD_MS = 30_000;

    private static final Object LOCK = new Object();
    private static boolean running = false;
    private static long runningSinceMs = 0;
    private static long runningGuardMs = RUN_GUARD_MS;

    private LaunchPlayHelper() {
    }

    /**
     * シーケンスを開始する (非同期)。
     *
     * @param targetPkg   起動して再生させたいアプリのパッケージ名
     * @param notifyOnFail 失敗時に「タップで音楽を再開」通知を出すか (起動時再開用)
     * @param onDone      終了時に必ず呼ばれるコールバック (任意、メインスレッド以外で呼ばれる場合あり)
     */
    public static void startSequence(Context ctx, final String targetPkg,
                                     final boolean notifyOnFail, final Runnable onDone) {
        startSequence(ctx, targetPkg, notifyOnFail, onDone, POLL_TIMEOUT_MS);
    }

    /**
     * ポーリング上限を指定できる開始経路 (v0.3.1)。
     * 起動時再開 (BootReceiver / リスナー接続時の保留消費) では
     * {@link #POLL_TIMEOUT_BOOT_MS} を渡して長めに待つ。
     */
    public static void startSequence(Context ctx, final String targetPkg,
                                     final boolean notifyOnFail, final Runnable onDone,
                                     final long pollTimeoutMs) {
        startSequence(ctx, targetPkg, notifyOnFail, onDone, pollTimeoutMs, null);
    }

    /**
     * 診断ログつきの開始経路 (v0.3.2)。起動時自動再開の経路
     * (BootReceiver / リスナー接続時 / 通知タップ) から呼ばれ、
     * 試行の結果を ResumeLog に記録する。attempt が null なら記録しない
     * (手動の再生シーケンス用)。再開ロジック自体は従来と同一。
     */
    public static void startSequence(Context ctx, final String targetPkg,
                                     final boolean notifyOnFail, final Runnable onDone,
                                     final long pollTimeoutMs,
                                     final ResumeLog.Attempt attempt) {
        if (ctx == null || targetPkg == null || targetPkg.isEmpty()) {
            if (attempt != null && ctx != null) {
                attempt.targetPkg = targetPkg == null ? "" : targetPkg;
                attempt.result = "失敗: 再開先が指定されなかった";
                ResumeLog.save(ctx, attempt);
            }
            if (onDone != null) onDone.run();
            return;
        }
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            if (running && now - runningSinceMs < runningGuardMs) {
                // 既に実行中なら二重には走らせない
                if (attempt != null) {
                    attempt.targetPkg = targetPkg;
                    attempt.result = "見送り: 別の再開処理が実行中だった";
                    ResumeLog.save(ctx, attempt);
                }
                if (onDone != null) onDone.run();
                return;
            }
            running = true;
            runningSinceMs = now;
            // ガードはこの実行が終わりきるまで効かせる (ポーリング上限 + 余裕30秒)
            runningGuardMs = Math.max(RUN_GUARD_MS, pollTimeoutMs + RUN_GUARD_MS);
        }
        final Context app = ctx.getApplicationContext();
        Thread t = new Thread(() -> {
            try {
                runSequence(app, targetPkg, notifyOnFail, pollTimeoutMs, attempt);
            } finally {
                synchronized (LOCK) {
                    running = false;
                }
                if (onDone != null) onDone.run();
            }
        }, "launch-play");
        t.setDaemon(true);
        t.start();
    }

    public static void startSequence(Context ctx, String targetPkg, boolean notifyOnFail) {
        startSequence(ctx, targetPkg, notifyOnFail, null);
    }

    private static void runSequence(Context app, String targetPkg, boolean notifyOnFail,
                                    long pollTimeoutMs, ResumeLog.Attempt attempt) {
        long startedElapsed = SystemClock.elapsedRealtime();
        if (attempt != null) attempt.targetPkg = targetPkg;
        MediaHub.attach(app);

        // 既に対象アプリのセッションがある場合
        MediaController existing = MediaHub.controllerForPackage(app, targetPkg);
        if (existing != null) {
            PlaybackState st = existing.getPlaybackState();
            boolean playing = st != null && st.getState() == PlaybackState.STATE_PLAYING;
            if (attempt != null) {
                attempt.sessionFound = true;
                attempt.sessionFoundSec = 0;
            }
            if (!playing) {
                MediaHub.playController(existing);
                if (attempt != null) attempt.playSent = true;
                completeLog(app, attempt, "成功: セッションが既にあり、再生を送った");
            } else {
                completeLog(app, attempt, "成功: 既に再生中だった");
            }
            return;
        }

        // 対象アプリを起動する
        boolean launched = false;
        try {
            Intent launch = app.getPackageManager().getLaunchIntentForPackage(targetPkg);
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                app.startActivity(launch);
                launched = true;
                if (attempt != null) attempt.launchResult = ResumeLog.LAUNCH_OK;
            } else {
                if (attempt != null) attempt.launchResult = ResumeLog.LAUNCH_NO_INTENT;
            }
        } catch (RuntimeException e) {
            // バックグラウンドからの画面起動が制限された場合など。
            // startActivity は例外ではなく無言で破棄されることもあるため、
            // 最終的な成否はセッション出現で判定する。
            launched = false;
            if (attempt != null) attempt.launchResult = ResumeLog.LAUNCH_EXCEPTION;
        }

        // セッションが現れるまでポーリング (上限は呼び出し側が指定。通常約12秒 / 起動時再開は約60秒)
        // 注意: ここでは controllerForPackage で「対象アプリのセッションそのもの」を待つ。
        // 起動直後のアプリはメタデータ空のセッションを先に作ることがあるが、
        // play を送る対象としては有効なので、空セッション判定はここでは行わない (v0.3.1)。
        long deadline = SystemClock.elapsedRealtime() + pollTimeoutMs;
        while (SystemClock.elapsedRealtime() < deadline) {
            try {
                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                completeLog(app, attempt, "失敗: 処理が中断された");
                return;
            }
            MediaHub.refreshSessions(app);
            MediaController c = MediaHub.controllerForPackage(app, targetPkg);
            if (c != null) {
                MediaHub.playController(c);
                if (attempt != null) {
                    attempt.sessionFound = true;
                    attempt.sessionFoundSec =
                            (SystemClock.elapsedRealtime() - startedElapsed) / 1000;
                    attempt.playSent = true;
                }
                completeLog(app, attempt, "成功: アプリを起動し、セッションへ再生を送った");
                return;
            }
            // 対象セッションのいずれかが再生を始めていれば、それ以上は邪魔しない。
            // 対象外セッション (ニュース読み上げ等) が再生中でも起動は妨げない (v0.2.2)
            if (MediaHub.anyTargetSessionPlaying(app, null)) {
                completeLog(app, attempt, "見送り: 他の音楽が再生を始めたため中断した");
                return;
            }
        }

        // ここまで来たら失敗 (未インストール / 起動制限 / セッション未作成)
        boolean notified = false;
        if (notifyOnFail) {
            notified = ResumeNotifier.post(app);
        }
        if (attempt != null) attempt.notified = notified;
        completeLog(app, attempt,
                "失敗: セッションが現れなかった (" + (pollTimeoutMs / 1000) + "秒待った)");
    }

    /** 診断ログへ結果を書き込んで保存する (attempt が null なら何もしない、v0.3.2)。 */
    private static void completeLog(Context app, ResumeLog.Attempt attempt, String result) {
        if (attempt == null) return;
        attempt.result = result;
        ResumeLog.save(app, attempt);
    }

    /**
     * パッケージがインストールされていて起動可能か。
     * 注意: Android 11 以降は manifest の <queries> 宣言が無いパッケージについて
     * getLaunchIntentForPackage が null を返す (未インストールと誤判定する)。
     * 対象リストの全12アプリは AndroidManifest.xml で宣言済み (v0.2.1 で3件、
     * v0.3.2 で全件に拡大)。
     */
    public static boolean isLaunchable(Context ctx, String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        try {
            return ctx.getPackageManager().getLaunchIntentForPackage(pkg) != null;
        } catch (RuntimeException e) {
            return false;
        }
    }
}
