package com.wellvil.musicdeckwidget;

import android.content.Context;
import android.content.Intent;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.SystemClock;
import android.view.KeyEvent;

import java.util.List;

/**
 * 「対象アプリを起動 → セッションが現れるのを待つ → 再生を送る →
 * 実際に再生が始まったかを確認する」シーケンス。
 * ウィジェットのレシーバーから直接長時間処理をしないよう、専用スレッドで実行する。
 * 呼び出し元は MediaListenerService / BootReceiver / MainActivity /
 * WidgetLaunchActivity を想定。
 *
 * v0.4.9: 成功の定義を「再生を送れた」から「再生を確認できた」に変えた。
 * 2026-12-26 の AI BOX 実機で、再生中に USB ケーブルを抜く突然の電源断を
 * 再現したところ、再開ログは「成功 (セッション発見・再生送信済み)」と
 * 記録されたのに実際は再生が始まらず、数分後にはセッション自体が消えて
 * いた。冷えた状態で立ち上がった Spotify は、最初の再生が飲み込まれて
 * セッションごと消えることがある。そこで v0.4.9 からは、再生を送った
 * あとも対象セッションを監視し続け、PlaybackState が PLAYING になるのを
 * 実際に観測できた場合だけを「成功」とする。PLAYING にならない間は
 * 間隔を空けて起こし直し (起動 + メディアボタン + 再生送信) を繰り返し、
 * 上限まで確認できなければ失敗として正直に記録する。
 *
 * v0.5.0: 起こし直しの際に、セッションはあるのに「再生する対象が
 * 選ばれていない」状態 (メタデータもキューも無い) なら、通常の再生
 * 送信ではなく「検索から再生」 (playFromSearch) に切り替える。
 * 2026-12-27 の AI BOX 実機で、ケーブル抜きの電源断後に冷間起動した
 * Spotify はセッションだけ作って再生するチャンネルが選ばれておらず、
 * 手動で開いて再生ボタンを押しても鳴らなかった (ユーザー確認)。
 * この状態では play() が何を再生すればよいか分からず効かないため、
 * 前回再生していた曲名で検索して再生を始める経路を用意する。
 * 検索結果から始まるので、電源を切る前に聴いていた曲・位置から
 * 再開するとは限らないが、「無音のまま失敗」より音楽が鳴り出す
 * ことを優先する。クエリに使える曲名が無ければ空クエリ (おまかせ)
 * で送る。
 *
 * v0.5.2: 検索から再生への切り替え条件に「セッションがエラー状態
 * (STATE_ERROR)」を追加した。2026-12-30 の AI BOX 実機で、通常終了
 * からの起動時に Amazon Music のセッションは曲名・キューを持ったまま
 * エラー状態になっており、通常の再生送信を5回繰り返しても鳴らなかった
 * (起こし直し5回・最後の状態: エラー)。曲が選ばれているのに再生
 * できない壊れた復元セッションには、play() ではなく検索から再生で
 * 新しい再生対象を作らせる方が効くはず、というのがこの変更の狙い。
 * あわせて、初回の起こしでも対象セッションがエラー状態なら、最初から
 * 検索から再生を試す。
 *
 * v0.5.4: 同時実行ガードで見送られた起動系試行の扱いを変えた。
 * 2026-12-31 の AI BOX 実機では、起動時と接続時の試行が両方とも
 * 「別の再開処理が実行中だった」で見送られ、実行中だった処理の
 * 記録も写真の範囲に無く、自動再開の機会がそのまま失われた。
 * 対策として (1) 見送り記録に「実行中だった処理の経路と経過秒」を
 * 残す、(2) 起動系 (起動時/接続時/画面がついた時) の見送りは予約
 * として残し、実行中の処理が終わった時点で1回だけやり直す、
 * (3) MediaHub 経由の再生ボタンシーケンスにも記録を付ける
 * (v0.5.3 までは無記録で、ガードの保持者が追えなかった)。
 */
public final class LaunchPlayHelper {

    /** 手動シーケンス (ウィジェット/アプリ画面の再生ボタン) の監視上限 (約12秒)。 */
    public static final long POLL_TIMEOUT_MS = 12_000;
    /** 自動再開用の確認監視の上限 (約180秒、v0.4.9)。
     *  起動直後は通知リスナーの接続や対象アプリの冷間起動が遅れるうえ、
     *  冷えた状態の対象アプリは最初の再生を飲み込むことがあるため、
     *  「起こして再生を確認する」までをこの長さで粘る。 */
    public static final long CONFIRM_TIMEOUT_MS = 180_000;
    /** ウィジェットのボタン経路の確認監視の上限 (約60秒、v0.4.9)。
     *  確認ロジック自体は自動再開と同一だが、ユーザーが目の前でボタンを
     *  押している経路なので、中継 Activity を約3分も残さないよう短めにする。 */
    public static final long CONFIRM_TIMEOUT_WIDGET_MS = 60_000;
    private static final long POLL_INTERVAL_MS = 1_000;
    /** 起こし直しを行う経過秒 (v0.4.9)。初回の起こし (開始直後) に加え、
     *  監視中に「セッションが無い／一時停止のまま／セッションが消えた」
     *  状態が続く場合、このタイミングで起動 + メディアボタン + 再生送信を
     *  やり直す。v0.4.7 の起動リトライ (8/20/35秒) と v0.4.8 の
     *  メディアボタン再送 (15秒) は、この起こし直しに統合した。 */
    private static final long[] WAKE_ATTEMPT_AT_SEC = {15, 45, 90, 150};
    /** 保険通知を前倒しする経過時間。長い監視では、再生を確認できないまま
     *  この時間が過ぎたら、最後まで待たずに保険通知を1回だけ出す
     *  (ユーザーが早く気づいて手動で開けるように、v0.4.7 から)。 */
    private static final long EARLY_NOTIFY_AT_MS = 15_000;
    /** 前倒し通知の対象とする監視上限の下限。
     *  長い監視 (自動再開の180秒) だけを対象にし、短い経路では従来どおり
     *  最後にだけ出すための線引き。 */
    private static final long EARLY_NOTIFY_MIN_TIMEOUT_MS = 30_000;
    /** 同時実行ガードが残り続ける上限の既定値。実際の上限は実行ごとに
     *  「監視上限 + 余裕」で決める (延長シーケンス中も二重実行を防ぐため)。 */
    private static final long RUN_GUARD_MS = 30_000;

    private static final Object LOCK = new Object();
    private static boolean running = false;
    private static long runningSinceMs = 0;
    private static long runningGuardMs = RUN_GUARD_MS;
    /** 実行中シーケンスの経路 (v0.5.4)。見送られた試行の記録に
     * 「何が実行中だったか」を残すために保持する。 */
    private static String runningRoute = "";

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
     * 監視上限を指定できる開始経路。
     * 自動再開 (BootReceiver / リスナー接続時 / アプリを開いた時 / 通知タップ)
     * では {@link #CONFIRM_TIMEOUT_MS} を、ウィジェットのボタン経路では
     * {@link #CONFIRM_TIMEOUT_WIDGET_MS} を渡す。
     * 引数名は v0.4.9 で pollTimeoutMs から confirmTimeoutMs に変えた
     * (意味が「セッション出現待ち」から「再生確認までの監視」に変わったため)。
     */
    public static void startSequence(Context ctx, final String targetPkg,
                                     final boolean notifyOnFail, final Runnable onDone,
                                     final long confirmTimeoutMs) {
        startSequence(ctx, targetPkg, notifyOnFail, onDone, confirmTimeoutMs, null);
    }

    /**
     * 診断ログつきの開始経路 (v0.3.2)。起動時自動再開の経路
     * (BootReceiver / リスナー接続時 / 通知タップ) から呼ばれ、
     * 試行の結果を ResumeLog に記録する。attempt が null なら記録しない
     * (手動の再生シーケンス用)。
     */
    public static void startSequence(Context ctx, final String targetPkg,
                                     final boolean notifyOnFail, final Runnable onDone,
                                     final long confirmTimeoutMs,
                                     final ResumeLog.Attempt attempt) {
        startInternal(ctx, null, targetPkg, notifyOnFail, onDone, confirmTimeoutMs, attempt);
    }

    /**
     * フォアグラウンド文脈 (Activity) からの開始経路 (v0.4.7)。
     * アプリを開いた時の再開・通知タップ経路 (MainActivity) と
     * ウィジェットのボタン経路 (WidgetLaunchActivity) から使う。
     * 対象アプリの起動 (startActivity) には渡された Activity の Context を
     * そのまま使う。アプリケーション Context 経由だと、画面が前面にある
     * 状況でもバックグラウンド起動とみなされ、起動が無言で破棄される
     * 恐れがあるため。Activity への参照はシーケンス実行中 (監視上限まで)
     * だけ保持し、画面が先に閉じられた場合の起動失敗は
     * tryLaunch 側で例外として記録される。
     */
    public static void startSequenceFromForeground(Context ctx, final String targetPkg,
                                                   final boolean notifyOnFail,
                                                   final Runnable onDone,
                                                   final long confirmTimeoutMs,
                                                   final ResumeLog.Attempt attempt) {
        startInternal(ctx, ctx, targetPkg, notifyOnFail, onDone, confirmTimeoutMs, attempt);
    }

    /**
     * 開始処理の本体。launchCtx が null でない場合は対象アプリの起動に
     * その Context を使い、null の場合はアプリケーション Context を使う。
     */
    private static void startInternal(Context ctx, final Context launchCtx,
                                      final String targetPkg,
                                      final boolean notifyOnFail, final Runnable onDone,
                                      final long confirmTimeoutMs,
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
                    // v0.5.4: 実行中だった処理の経路と経過秒も残す。
                    // 「何に阻まれたか」が次の診断で分かるようにするため。
                    String holder = runningRoute == null || runningRoute.isEmpty()
                            ? "不明な処理" : ResumeLog.labelOf(runningRoute);
                    long ageSec = Math.max(0, (now - runningSinceMs) / 1000);
                    attempt.result = "見送り: 別の再開処理が実行中だった"
                            + " (実行中: " + holder + "、開始から約" + ageSec + "秒)";
                    // v0.5.4: 起動系の見送りは、実行中の処理が終わった
                    // 時点で1回だけやり直せるよう予約しておく。
                    if (isAutoRoute(attempt.route)) {
                        // v0.5.9: 再開先も一緒に予約する (やり直し時に
                        // 候補を再判定すると、状態の上書きで消えるため)
                        MusicSettings.markGuardRetry(ctx, attempt.route, targetPkg);
                    }
                    ResumeLog.save(ctx, attempt);
                }
                if (onDone != null) onDone.run();
                return;
            }
            running = true;
            runningSinceMs = now;
            runningRoute = attempt != null ? attempt.route : "";
            // ガードはこの実行が終わりきるまで効かせる (監視上限 + 余裕30秒)
            runningGuardMs = Math.max(RUN_GUARD_MS, confirmTimeoutMs + RUN_GUARD_MS);
        }
        final Context app = ctx.getApplicationContext();
        // 起動に使う Context: フォアグラウンド経路では呼び出し元の Activity を
        // 優先し、それ以外はアプリケーション Context (v0.4.7)
        final Context launch = launchCtx != null ? launchCtx : app;
        Thread t = new Thread(() -> {
            try {
                runSequence(app, launch, targetPkg, notifyOnFail, confirmTimeoutMs, attempt);
            } finally {
                synchronized (LOCK) {
                    running = false;
                    runningRoute = "";
                }
                // v0.5.4: 競合で見送られた起動系試行の予約があれば、
                // この処理の終了をきっかけに1回だけやり直す。
                maybeStartGuardRetry(app);
                if (onDone != null) onDone.run();
            }
        }, "launch-play");
        t.setDaemon(true);
        t.start();
    }

    public static void startSequence(Context ctx, String targetPkg, boolean notifyOnFail) {
        startSequence(ctx, targetPkg, notifyOnFail, null);
    }

    /** 起動系の経路 (起動時/接続時/画面がついた時) かどうか (v0.5.4)。 */
    private static boolean isAutoRoute(String route) {
        return ResumeLog.ROUTE_BOOT.equals(route)
                || ResumeLog.ROUTE_LISTENER.equals(route)
                || ResumeLog.ROUTE_SCREEN_ON.equals(route);
    }

    /**
     * 競合で見送られた起動系試行のやり直し (v0.5.4)。
     * 予約 (MusicSettings の guard retry) が今回の起動のものとして
     * 残っていて、候補があり、他の音楽も候補自身も再生していない
     * 場合に限り、見送られた経路の名前で試行を1回だけ開始する。
     * 予約は消費式なので、やり直した試行が再び見送られても連鎖しない。
     *
     * v0.5.9: 再開先は予約時点のもの (見送られた試行の再開先) を
     * そのまま使う。v0.5.8 までは終了時点で候補を再判定し、再開
     * マーカーの残存も条件にしていたため、試行中に保存状態が
     * 上書きされると候補が消え、やり直しが無言で止まっていた
     * (2027-01-02 の実機ログで判明)。あわせて、条件を満たさず
     * やり直さなかった場合も理由を再開ログに残すようにした。
     */
    private static void maybeStartGuardRetry(Context app) {
        try {
            String route = MusicSettings.consumeGuardRetry(app);
            if (route == null) return;
            String storedTarget = MusicSettings.consumeGuardRetryTarget(app);
            if (!MusicSettings.isBootResumeEnabled(app)) {
                ResumeLog.recordSkip(app, route, storedTarget,
                        "やり直し条件を満たさなかった (起動時の自動再開がオフ)");
                return;
            }
            String target = storedTarget;
            if (target == null || target.isEmpty()
                    || !MusicSettings.isTargetPkg(app, target)
                    || !isLaunchable(app, target)) {
                // 予約時点の再開先が使えない場合だけ、候補から選び直す
                String candidate = MusicSettings.resumeCandidatePkg(app);
                if (candidate != null && !candidate.isEmpty()
                        && MusicSettings.isTargetPkg(app, candidate)
                        && isLaunchable(app, candidate)) {
                    target = candidate;
                } else {
                    target = MusicSettings.getDefaultPkg(app);
                }
            }
            if (target == null || target.isEmpty()) {
                ResumeLog.recordSkip(app, route, "",
                        "やり直し条件を満たさなかった (再開先のアプリが決まらなかった)");
                return;
            }
            MediaHub.attach(app);
            MediaController cc = MediaHub.controllerForPackage(app, target);
            if (cc != null && stateOf(cc) == PlaybackState.STATE_PLAYING) {
                ResumeLog.recordSkip(app, route, target,
                        "やり直し条件を満たさなかった (既に再生が始まっていた)");
                return;
            }
            if (MediaHub.anyTargetSessionPlaying(app, target)) {
                ResumeLog.recordSkip(app, route, target,
                        "やり直し条件を満たさなかった (他の音楽が再生を始めていた)");
                return;
            }
            ResumeLog.Attempt retry = ResumeLog.beginAttempt(app, route);
            retry.note = "競合で見送られた試行のやり直し";
            startSequence(app, target, true, null, CONFIRM_TIMEOUT_MS, retry);
        } catch (RuntimeException ignored) {
            // やり直しができなくても本処理には影響させない
        }
    }

    /**
     * 対象アプリの起動を1回試す (v0.4.7 で切り出し)。
     * 試行回数を attempt.launchAttempts に数え、結果 (最後の試行のもの) を
     * attempt.launchResult に残す。startActivity は例外ではなく無言で
     * 破棄されることもあるため、戻り値は「送れたかどうか」までで、
     * 最終的な成否はセッション出現と再生確認で判定する。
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

    /** セッションの再生状態を安全に読む (セッションが途中で消えた場合は STATE_NONE)。 */
    private static int stateOf(MediaController c) {
        if (c == null) return PlaybackState.STATE_NONE;
        try {
            PlaybackState st = c.getPlaybackState();
            return st != null ? st.getState() : PlaybackState.STATE_NONE;
        } catch (RuntimeException e) {
            return PlaybackState.STATE_NONE;
        }
    }

    /**
     * セッションに「再生する対象」が選ばれていない状態か (v0.5.0)。
     * メタデータ (曲名) が無く、再生キューも空なら、対象アプリは
     * チャンネル未選択とみなす。この状態では通常の再生送信が効かない
     * (2026-12-27 実機)。判定に失敗したら「対象あり」側に倒し、
     * 従来の起こし方を続ける。
     */
    private static boolean hasNoPlaybackContext(MediaController c) {
        if (c == null) return false;
        try {
            MediaMetadata md = c.getMetadata();
            boolean noMeta = true;
            if (md != null) {
                String title = md.getString(MediaMetadata.METADATA_KEY_TITLE);
                if (title == null || title.isEmpty()) {
                    title = md.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
                }
                noMeta = title == null || title.isEmpty();
            }
            List<MediaSession.QueueItem> queue = c.getQueue();
            boolean noQueue = queue == null || queue.isEmpty();
            return noMeta && noQueue;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * 検索から再生する (v0.5.0)。TransportControls.playFromSearch は
     * 音声アシスタントの「○○を再生して」と同じ仕組みで、対象アプリに
     * 検索結果やおすすめから再生を始めさせる。前回再生していた曲名が
     * 対象アプリのものとして残っていればそれをクエリにし、無ければ
     * 空クエリ (おまかせ) で送る。送れたら true。
     * 試行は attempt.searchPlayCount / searchPlayLabel に記録する。
     */
    private static boolean trySearchPlay(Context app, MediaController c,
                                         String targetPkg, ResumeLog.Attempt attempt) {
        try {
            String query = "";
            String label = "おまかせ検索";
            if (targetPkg != null && targetPkg.equals(MusicSettings.getLastTrackPkg(app))) {
                String title = MusicSettings.getLastTrackTitle(app);
                String artist = MusicSettings.getLastTrackArtist(app);
                if (title != null && !title.isEmpty()) {
                    query = artist == null || artist.isEmpty()
                            ? title : title + " " + artist;
                    label = "前回の曲名で検索";
                }
            }
            c.getTransportControls().playFromSearch(query, null);
            if (attempt != null) {
                attempt.searchPlayCount++;
                attempt.searchPlayLabel = label;
            }
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 再生状態の表示名 (再開ログの「最後の状態」用)。 */
    private static String stateLabel(int state) {
        switch (state) {
            case PlaybackState.STATE_PLAYING:
                return "再生中";
            case PlaybackState.STATE_PAUSED:
                return "一時停止";
            case PlaybackState.STATE_BUFFERING:
                return "バッファリング";
            case PlaybackState.STATE_STOPPED:
                return "停止";
            case PlaybackState.STATE_ERROR:
                return "エラー";
            case PlaybackState.STATE_NONE:
                return "なし";
            default:
                return "その他";
        }
    }

    /**
     * シーケンス本体 (v0.4.9 で「再生確認型」に作り替え)。
     *
     * 流れ:
     * 1. 初回の起こし: 対象セッションが既にあればそれを使い (再生中なら
     *    その時点で成功確定)、無ければ起動 + メディアボタンで起こす。
     * 2. 確認ループ: 1秒ごとにセッションを取り直し、PLAYING を実際に
     *    観測できたら成功として終える。セッションが現れたら (再出現を
     *    含む) 再生を送る。セッションが無い／一時停止のまま／消えた
     *    場合は、所定の経過時間 (15/45/90/150秒) で起こし直す。
     * 3. 中断条件: 監視中にユーザー自身がウィジェット等から一時停止
     *    したら (自前フラグの記録が開始時点から変化したら) 打ち切る。
     *    別の対象セッションが再生を始めた場合も邪魔をせず打ち切る。
     * 4. 上限まで PLAYING を確認できなければ失敗として、起こし直しの
     *    回数・セッション発見の有無・最後に観測した状態まで含めて
     *    正直に記録する。
     *
     * 注意: ここでは controllerForPackage で「対象アプリのセッション
     * そのもの」を見る。起動直後のアプリはメタデータ空のセッションを
     * 先に作ることがあるが、再生を送る対象としては有効なので、空
     * セッション判定はここでは行わない (v0.3.1 から不変)。
     * 見張り役 (音声割り込み後の自動再開、MediaHub 側) とは別物で、
     * そちらの挙動には一切触れない。
     */
    private static void runSequence(Context app, Context launchCtx, String targetPkg,
                                    boolean notifyOnFail,
                                    long confirmTimeoutMs, ResumeLog.Attempt attempt) {
        long startedElapsed = SystemClock.elapsedRealtime();
        if (attempt != null) attempt.targetPkg = targetPkg;
        MediaHub.attach(app);

        // 中断判定の基準: 開始時点の「自分で一時停止した」記録。
        // 監視中にこの値が変化したら = ユーザーがウィジェット等から
        // 一時停止したので、再開の試行を打ち切る。値そのものの比較に
        // するのは、AI BOX のように起動直後の壁時計が大きくずれている
        // 端末で、過去セッションの記録 (同期済み時計) が「開始より後」に
        // 見えて誤って打ち切るのを防ぐため (記録は操作が無ければ変化しない)。
        final long selfPauseBaseline = MusicSettings.getSelfPauseAt(app);

        int wakeAttempts = 0;
        boolean sessionEverFound = false;
        // 現在現れているセッションへ再生を送ったか。セッションが消えたら
        // リセットし、再出現した時に送り直す。
        boolean playSentForSession = false;
        int lastState = PlaybackState.STATE_NONE;

        // ---- 初回の起こし (1回目) ----
        wakeAttempts++;
        MediaController existing = MediaHub.controllerForPackage(app, targetPkg);
        if (existing != null) {
            sessionEverFound = true;
            if (attempt != null) {
                attempt.sessionFound = true;
                attempt.sessionFoundSec = 0;
            }
            lastState = stateOf(existing);
            if (lastState == PlaybackState.STATE_PLAYING) {
                // 既に再生中 = 再生の確認まで取れているので成功で確定する
                if (attempt != null) {
                    attempt.confirmSec = 0;
                    attempt.wakeAttempts = wakeAttempts;
                    attempt.lastStateLabel = stateLabel(lastState);
                }
                completeLog(app, attempt, "成功: 既に再生中だった");
                return;
            }
            // v0.5.2: 既存セッションがエラー状態なら、通常の再生送信は
            // 効かない (2026-12-30 実機、Amazon Music) ため、最初から
            // 検索から再生を試す。検索が送れなければ通常の再生に倒す。
            boolean searchedFirst = false;
            if (lastState == PlaybackState.STATE_ERROR
                    && (attempt == null || attempt.searchPlayCount < 2)) {
                searchedFirst = trySearchPlay(app, existing, targetPkg, attempt);
            }
            if (!searchedFirst) {
                MediaHub.playController(existing);
            }
            playSentForSession = true;
            if (attempt != null) attempt.playSent = true;
        } else {
            tryLaunch(launchCtx, targetPkg, attempt);
            // v0.4.8: 起動試行の直後にメディアボタン (再生) も送る。
            // startActivity が届かない端末でも、こちらの経路で対象アプリが
            // 起きて再生を始めることがある。
            sendMediaPlayButton(app, targetPkg, attempt);
        }
        if (attempt != null) attempt.wakeAttempts = wakeAttempts;

        // ---- 再生確認ループ ----
        int wakeIdx = 0;
        boolean earlyNotified = false;
        boolean notified = false;
        long deadline = startedElapsed + confirmTimeoutMs;
        while (SystemClock.elapsedRealtime() < deadline) {
            try {
                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                if (attempt != null) {
                    attempt.wakeAttempts = wakeAttempts;
                    attempt.lastStateLabel = sessionEverFound
                            ? stateLabel(lastState) : "セッションなし";
                }
                completeLog(app, attempt, "失敗: 処理が中断された");
                return;
            }
            long elapsedMs = SystemClock.elapsedRealtime() - startedElapsed;

            // 中断条件: ユーザーが自分で一時停止した (自前フラグの変化)。
            // 自分で止めた音楽を、確認ループが勝手に再開してはいけない。
            if (MusicSettings.getSelfPauseAt(app) != selfPauseBaseline) {
                if (attempt != null) {
                    attempt.wakeAttempts = wakeAttempts;
                    attempt.lastStateLabel = sessionEverFound
                            ? stateLabel(lastState) : "セッションなし";
                }
                completeLog(app, attempt,
                        "見送り: ユーザーが一時停止したため中断した");
                return;
            }

            MediaHub.refreshSessions(app);
            MediaController c = MediaHub.controllerForPackage(app, targetPkg);
            if (c != null) {
                if (!sessionEverFound) {
                    sessionEverFound = true;
                    if (attempt != null) {
                        attempt.sessionFound = true;
                        attempt.sessionFoundSec = elapsedMs / 1000;
                    }
                }
                lastState = stateOf(c);
                if (lastState == PlaybackState.STATE_PLAYING) {
                    // 成功の定義 (v0.4.9): 再生を実際に観測できたこと
                    long confirmSec = elapsedMs / 1000;
                    if (attempt != null) {
                        attempt.confirmSec = confirmSec;
                        attempt.wakeAttempts = wakeAttempts;
                        attempt.lastStateLabel = stateLabel(lastState);
                    }
                    completeLog(app, attempt,
                            "成功: 再生を確認できた (約" + confirmSec + "秒)");
                    return;
                }
                if (!playSentForSession) {
                    // 現れたばかり (または消えて戻った) セッションへ再生を送る
                    MediaHub.playController(c);
                    playSentForSession = true;
                    if (attempt != null) attempt.playSent = true;
                }
            } else {
                // セッションが無い、または一度現れて消えた
                playSentForSession = false;
                // 対象外ではない別の対象セッションが再生を始めていれば、
                // それ以上は邪魔しない (v0.2.2 からある見送り)。
                // 対象セッション自体は上の分岐で PLAYING を確認済みなので、
                // ここに来るのは対象が再生していない時だけ。
                if (MediaHub.anyTargetSessionPlaying(app, targetPkg)) {
                    if (attempt != null) {
                        attempt.wakeAttempts = wakeAttempts;
                        attempt.lastStateLabel = sessionEverFound
                                ? stateLabel(lastState) : "セッションなし";
                    }
                    completeLog(app, attempt,
                            "見送り: 他の音楽が再生を始めたため中断した");
                    return;
                }
            }

            // 起こし直し: 所定の経過時間に達したら、起動 + メディアボタン +
            // (セッションがあれば) 再生送信をやり直す。冷えた状態の対象
            // アプリは最初の再生を飲み込んでセッションごと消えることが
            // あるため (2026-12-26 実機)、1回で終わらせない。
            // 起動インテント自体が無い場合は起動だけ繰り返さない
            // (メディアボタンと再生送信は試す)。
            if (wakeIdx < WAKE_ATTEMPT_AT_SEC.length
                    && elapsedMs >= WAKE_ATTEMPT_AT_SEC[wakeIdx] * 1000L) {
                wakeIdx++;
                wakeAttempts++;
                if (attempt != null) attempt.wakeAttempts = wakeAttempts;
                if (attempt == null
                        || !ResumeLog.LAUNCH_NO_INTENT.equals(attempt.launchResult)) {
                    tryLaunch(launchCtx, targetPkg, attempt);
                }
                sendMediaPlayButton(app, targetPkg, attempt);
                MediaController c2 = MediaHub.controllerForPackage(app, targetPkg);
                if (c2 != null && stateOf(c2) != PlaybackState.STATE_PLAYING) {
                    // v0.5.0: 再生する対象が選ばれていないセッションには
                    // 通常の再生送信が効かないため、検索から再生する
                    // 起こし方に切り替える (1回の試行につき最大2回まで)。
                    // v0.5.2: エラー状態のセッションも同じ扱いにする。
                    // 曲が選ばれているのにエラーで再生できない復元
                    // セッション (Amazon Music の通常終了後など) には、
                    // play() の繰り返しが効かなかった (2026-12-30 実機)。
                    boolean searched = false;
                    if ((attempt == null || attempt.searchPlayCount < 2)
                            && (hasNoPlaybackContext(c2)
                                    || stateOf(c2) == PlaybackState.STATE_ERROR)) {
                        searched = trySearchPlay(app, c2, targetPkg, attempt);
                    }
                    if (!searched) {
                        MediaHub.playController(c2);
                    }
                    playSentForSession = true;
                    if (attempt != null) attempt.playSent = true;
                }
            }

            // 保険通知の前倒し: 長い監視で再生を確認できないまま 15 秒
            // 過ぎたら、最後まで待たずに1回だけ出す (v0.4.7 から)。
            // その後再生を確認できて成功しても通知は残るが、タップ側の
            // 再開判定で二重再生にはならない。最後の失敗時には
            // earlyNotified を見て二重に出さない。
            if (!earlyNotified && notifyOnFail
                    && confirmTimeoutMs >= EARLY_NOTIFY_MIN_TIMEOUT_MS
                    && elapsedMs >= EARLY_NOTIFY_AT_MS) {
                earlyNotified = true;
                if (ResumeNotifier.post(app)) {
                    notified = true;
                    if (attempt != null) attempt.notified = true;
                }
            }
        }

        // ここまで来たら失敗 (未インストール / 起動制限 / セッション未作成 /
        // 再生が飲み込まれた等)。確認できなかったことを正直に記録する。
        if (notifyOnFail && !earlyNotified) {
            notified = ResumeNotifier.post(app);
        }
        long timeoutSec = confirmTimeoutMs / 1000;
        String lastLabel = sessionEverFound ? stateLabel(lastState) : "セッションなし";
        if (attempt != null) {
            attempt.notified = notified;
            attempt.wakeAttempts = wakeAttempts;
            attempt.lastStateLabel = lastLabel;
        }
        String result;
        if (sessionEverFound) {
            result = "失敗: 再生を送ったが、再生開始を確認できなかった"
                    + " (起こし直し" + wakeAttempts + "回、セッションは見つかった"
                    + "、最後の状態: " + lastLabel + "、" + timeoutSec + "秒監視)";
        } else {
            result = "失敗: セッションが現れず、再生開始を確認できなかった"
                    + " (起こし直し" + wakeAttempts + "回、" + timeoutSec + "秒監視)";
        }
        completeLog(app, attempt, result);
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
