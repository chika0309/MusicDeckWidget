package com.wellvil.musicdeckwidget;

import android.content.Context;
import android.content.Intent;
import android.media.session.MediaController;
import android.media.session.PlaybackState;
import android.os.SystemClock;
import android.view.KeyEvent;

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
    /** 起動リトライを行う経過秒 (開始時点の初回起動に加えた追加試行、v0.4.7)。
     *  起動直後はバックグラウンドからの startActivity が無言で破棄されたり、
     *  システムの混雑で起動が届かなかったりするため、セッションが現れない
     *  間は間隔を空けて複数回試す (2026-12-25 AI BOX 実機で、起動1回では
     *  60秒待ってもセッションが現れなかった)。 */
    private static final long[] LAUNCH_RETRY_AT_SEC = {8, 20, 35};
    /** 保険通知を前倒しする経過時間 (v0.4.7)。起動時再開の長いポーリングでは、
     *  セッションが現れないままこの時間が過ぎたら、最後まで待たずに
     *  保険通知を1回だけ出す (ユーザーが早く気づいて手動で開けるように)。 */
    private static final long EARLY_NOTIFY_AT_MS = 15_000;
    /** 前倒し通知の対象とするポーリング上限の下限 (v0.4.7)。
     *  起動時再開 (60秒) だけを対象にし、通常経路 (12秒) では従来どおり
     *  最後にだけ出すための線引き。 */
    private static final long EARLY_NOTIFY_MIN_TIMEOUT_MS = 30_000;
    /** メディアボタンをもう一度送る経過時間 (v0.4.8)。初回は起動試行の
     *  直後に送り、セッションが現れないままこの時間が過ぎたら再送する。
     *  startActivity と違いブロードキャストはバックグラウンド起動制限の
     *  対象外で、車のステアリング操作や BT ヘッドセットの再生ボタンと
     *  同じ経路で対象アプリを起こせる可能性がある。 */
    private static final long MEDIA_BUTTON_RETRY_AT_MS = 15_000;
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
        startInternal(ctx, null, targetPkg, notifyOnFail, onDone, pollTimeoutMs, attempt);
    }

    /**
     * フォアグラウンド文脈 (Activity) からの開始経路 (v0.4.7)。
     * アプリを開いた時の再開・通知タップ経路 (MainActivity) から使う。
     * 対象アプリの起動 (startActivity) には渡された Activity の Context を
     * そのまま使う。アプリケーション Context 経由だと、画面が前面にある
     * 状況でもバックグラウンド起動とみなされ、起動が無言で破棄される
     * 恐れがあるため。Activity への参照はシーケンス実行中 (ポーリング
     * 上限まで) だけ保持し、画面が先に閉じられた場合の起動失敗は
     * tryLaunch 側で例外として記録される。
     */
    public static void startSequenceFromForeground(Context ctx, final String targetPkg,
                                                   final boolean notifyOnFail,
                                                   final Runnable onDone,
                                                   final long pollTimeoutMs,
                                                   final ResumeLog.Attempt attempt) {
        startInternal(ctx, ctx, targetPkg, notifyOnFail, onDone, pollTimeoutMs, attempt);
    }

    /**
     * 開始処理の本体。launchCtx が null でない場合は対象アプリの起動に
     * その Context を使い、null の場合はアプリケーション Context を使う。
     */
    private static void startInternal(Context ctx, final Context launchCtx,
                                      final String targetPkg,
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
        // 起動に使う Context: フォアグラウンド経路では呼び出し元の Activity を
        // 優先し、それ以外はアプリケーション Context (v0.4.7)
        final Context launch = launchCtx != null ? launchCtx : app;
        Thread t = new Thread(() -> {
            try {
                runSequence(app, launch, targetPkg, notifyOnFail, pollTimeoutMs, attempt);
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

    /**
     * 対象アプリの起動を1回試す (v0.4.7 で切り出し)。
     * 試行回数を attempt.launchAttempts に数え、結果 (最後の試行のもの) を
     * attempt.launchResult に残す。startActivity は例外ではなく無言で
     * 破棄されることもあるため、戻り値は「送れたかどうか」までで、
     * 最終的な成否はセッション出現で判定する。
     */
    private static void tryLaunch(Context launchCtx, String targetPkg,
                                  ResumeLog.Attempt attempt) {
        if (attempt != null) attempt.launchAttempts++;
        try {
            Intent launch = launchCtx.getPackageManager()
                    .getLaunchIntentForPackage(targetPkg);
            if (launch == null) {
                if (attempt != null) attempt.launchResult = ResumeLog.LAUNCH_NO_INTENT;
                return;
            }
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            launchCtx.startActivity(launch);
            if (attempt != null) attempt.launchResult = ResumeLog.LAUNCH_OK;
        } catch (RuntimeException e) {
            // バックグラウンドからの画面起動が制限された場合など
            if (attempt != null) attempt.launchResult = ResumeLog.LAUNCH_EXCEPTION;
        }
    }

    /**
     * 対象アプリ宛てのメディアボタン (再生) を送る (v0.4.8)。
     * ACTION_MEDIA_BUTTON に KEYCODE_MEDIA_PLAY の KeyEvent を載せ、
     * setPackage で対象アプリだけに届ける明示的ブロードキャスト。
     * 車のステアリング操作や BT ヘッドセットの再生ボタンと同じ仕組みで、
     * Spotify 等はこれを受けて起動し再生を始めることがある。
     * startActivity がバックグラウンド起動制限で無言で破棄される端末
     * (AI BOX 実機) でも、ブロードキャスト自体は制限を受けない。
     * 実物のボタン操作に倣って ACTION_DOWN → ACTION_UP の順に送る。
     * 送れたら attempt.mediaButtonSent に記録する。端末によっては
     * レシーバーが公開されておらず届かないこともあるが、その場合は
     * 何も起きないだけで害はない。
     */
    private static void sendMediaPlayButton(Context app, String targetPkg,
                                            ResumeLog.Attempt attempt) {
        try {
            Intent down = new Intent(Intent.ACTION_MEDIA_BUTTON);
            down.setPackage(targetPkg);
            down.putExtra(Intent.EXTRA_KEY_EVENT,
                    new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY));
            app.sendBroadcast(down);
            Intent up = new Intent(Intent.ACTION_MEDIA_BUTTON);
            up.setPackage(targetPkg);
            up.putExtra(Intent.EXTRA_KEY_EVENT,
                    new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY));
            app.sendBroadcast(up);
            if (attempt != null) attempt.mediaButtonSent = true;
        } catch (RuntimeException e) {
            // 保護ブロードキャスト扱い等で送れない端末では諦める
        }
    }

    private static void runSequence(Context app, Context launchCtx, String targetPkg,
                                    boolean notifyOnFail,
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

        // 対象アプリを起動する (初回)
        tryLaunch(launchCtx, targetPkg, attempt);
        // v0.4.8: 起動試行の直後にメディアボタン (再生) も送る。
        // startActivity が届かない端末でも、こちらの経路で対象アプリが
        // 起きて再生を始めることがある。
        sendMediaPlayButton(app, targetPkg, attempt);

        // セッションが現れるまでポーリング (上限は呼び出し側が指定。通常約12秒 / 起動時再開は約60秒)
        // 注意: ここでは controllerForPackage で「対象アプリのセッションそのもの」を待つ。
        // 起動直後のアプリはメタデータ空のセッションを先に作ることがあるが、
        // play を送る対象としては有効なので、空セッション判定はここでは行わない (v0.3.1)。
        // v0.4.7: ポーリング中は起動リトライ (LAUNCH_RETRY_AT_SEC) と、
        // 起動時再開のみ保険通知の前倒し (EARLY_NOTIFY_AT_MS) を行う。
        // v0.4.8: あわせてメディアボタンの再送 (MEDIA_BUTTON_RETRY_AT_MS) を行う。
        int retryIdx = 0;
        boolean mediaButtonResent = false;
        boolean earlyNotified = false;
        boolean notified = false;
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
            long elapsedMs = SystemClock.elapsedRealtime() - startedElapsed;
            // 起動リトライ: セッションが現れないまま所定の経過時間に達したら
            // もう一度起動を試す (v0.4.7)。起動インテント自体が無い場合は
            // 繰り返しても無駄なので試さない。
            if (retryIdx < LAUNCH_RETRY_AT_SEC.length
                    && elapsedMs >= LAUNCH_RETRY_AT_SEC[retryIdx] * 1000) {
                retryIdx++;
                if (attempt == null
                        || !ResumeLog.LAUNCH_NO_INTENT.equals(attempt.launchResult)) {
                    tryLaunch(launchCtx, targetPkg, attempt);
                }
            }
            // メディアボタンの再送 (v0.4.8): 初回送信で対象アプリの起動が
            // 間に合わなかった場合に備え、15秒時点でもう一度だけ送る。
            if (!mediaButtonResent && elapsedMs >= MEDIA_BUTTON_RETRY_AT_MS) {
                mediaButtonResent = true;
                sendMediaPlayButton(app, targetPkg, attempt);
            }
            // 保険通知の前倒し: 起動時再開 (長いポーリング) でセッションが
            // 現れないまま 15 秒過ぎたら、最後まで待たずに1回だけ出す
            // (v0.4.7)。その後セッションが現れて成功しても通知は残るが、
            // タップ側の再開判定で二重再生にはならない。最後の失敗時には
            // earlyNotified を見て二重に出さない。
            if (!earlyNotified && notifyOnFail
                    && pollTimeoutMs >= EARLY_NOTIFY_MIN_TIMEOUT_MS
                    && elapsedMs >= EARLY_NOTIFY_AT_MS) {
                earlyNotified = true;
                if (ResumeNotifier.post(app)) {
                    notified = true;
                    if (attempt != null) attempt.notified = true;
                }
            }
        }

        // ここまで来たら失敗 (未インストール / 起動制限 / セッション未作成)
        if (notifyOnFail && !earlyNotified) {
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
