package com.wellvil.musicdeckwidget;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 起動時自動再開の診断ログ (v0.3.2)。
 * 再開の試行ごとに「どこで何が起きたか」を端末内 (SharedPreferences) に
 * 直近 {@link #MAX_ENTRIES} 件まで記録し、アプリ画面の「再開ログ」で読めるようにする。
 * 再開に失敗した時に、推測ではなく記録から原因を切り分けるためのもの。
 * 記録するだけで、再開ロジック自体には一切関与しない。
 */
public final class ResumeLog {

    /** 経路: 端末の起動完了 (BootReceiver)。 */
    public static final String ROUTE_BOOT = "boot";
    /** 経路: 通知リスナー接続時の保留消費 (MediaListenerService)。 */
    public static final String ROUTE_LISTENER = "listener";
    /** 経路: 「タップで音楽を再開」通知のタップ (MainActivity)。 */
    public static final String ROUTE_NOTIFICATION = "notification";
    /** 経路: アプリを開いた時 (MainActivity、v0.3.3)。裏側の再開が届かなかった場合に、
     *  保留マーカーが残っていればフォアグラウンドから試みた試行。 */
    public static final String ROUTE_APP_OPEN = "app_open";
    /** 経路: ウィジェットの再生ボタン (v0.4.8)。セッションが無い時にボタンが
     *  直接起動ボタンになっており、タップで WidgetLaunchActivity 経由で
     *  フォアグラウンドから試みた試行。 */
    public static final String ROUTE_WIDGET = "widget";
    /** 経路: 画面がついた時 (v0.5.3)。画面なしで起動した起動 (リモート
     *  エンジンスタート等) で、車側ディスプレイが後からついたタイミングで
     *  MediaListenerService がやり直した試行。 */
    public static final String ROUTE_SCREEN_ON = "screen_on";
    /** 経路: 再生ボタン (v0.5.4)。セッションが無い状態でウィジェットや
     *  アプリ画面の再生ボタンが押され、MediaHub 経由で「起動して再生」
     *  シーケンスが走った試行。v0.5.3 までは記録が残らず、同時実行
     *  ガードの保持者がログから追えなかった。 */
    public static final String ROUTE_PLAY_BUTTON = "play_button";

    /** アプリ起動の結果: まだ起動していない (既存セッションで完結した場合など)。 */
    public static final String LAUNCH_NONE = "none";
    /** アプリ起動の結果: 起動インテントを例外なく送れた
     *  (実際に前面に出た保証はない。表示文言は launchLabel 参照、v0.3.3)。 */
    public static final String LAUNCH_OK = "ok";
    /** アプリ起動の結果: 起動インテントが無かった (未インストール扱い等)。 */
    public static final String LAUNCH_NO_INTENT = "no_intent";
    /** アプリ起動の結果: 起動時に例外が出た。 */
    public static final String LAUNCH_EXCEPTION = "exception";

    private static final String PREFS = "resume_log";
    private static final String KEY_ENTRIES = "entries";
    private static final int MAX_ENTRIES = 10;

    private ResumeLog() {
    }

    /** 1回分の再開試行の記録。経路側で作り、LaunchPlayHelper が中身を埋めて保存する。 */
    public static final class Attempt {
        public final long startedAtMs;
        public final String route;
        // 試行開始時点の保存状態 (MusicSettings の「最後の再生状態」)
        public final boolean hasSavedState;
        public final boolean savedPlaying;
        public final String savedPkg;
        public final long savedAgeSec;
        // 前セッションのスナップショット (v0.4.5)。起動直後の上書きで現在の保存状態が
        // 「一時停止」になっていても、電源を切る前が再生中だったかはこちらで分かる。
        // prevAgeSec は saved_at が未来 (起動直後の時計ずれ) の時は -1 = 経過時間不明。
        public final boolean hasPrevState;
        public final boolean prevPlaying;
        public final String prevPkg;
        public final long prevAgeSec;
        // 診断情報 (v0.4.6)。次に失敗しても写真1枚で理由が分かるように、
        // 起動検出まわりの生値をそのまま残す。
        // bootSeq は自前の起動連番、bootCountRaw は Settings.Global.BOOT_COUNT の
        // 生値 (AI BOX では -1 = 取得不可。判定には使っていないことの証拠にもなる)。
        // aliveGapSec は「前セッション最終保存と生存確認 last_alive_at の差 (秒)」で、
        // 電源断直前の一時停止かどうかの判定材料。不明な場合は -1。
        // noisyGapSec / activeGapSec は符号付きで、「出力先ロスト受信
        // (last_noisy_at) / 画面オン最終確認 (last_active_at) が最終保存の
        // 何秒前 (-)・何秒後 (+) か」。記録が無い場合は hasNoisy / hasActive が false。
        // 次回失敗時に、どの信号が存在したかが写真で分かるようにするためのもの。
        public final int bootSeq;
        public final int bootCountRaw;
        // 今回の起動が「画面なしで始まった起動」として記録されているか
        // (v0.5.9)。「画面がついた時」再開が発動しない時、それが
        // 記録自体が無いためかがログだけで切り分けられるようにする。
        public final boolean headlessBoot;
        public final long aliveGapSec;
        public final boolean hasNoisy;
        public final long noisyGapSec;
        public final boolean hasActive;
        public final long activeGapSec;
        // 保険通知の許可状態 (試行開始時点)
        public final boolean notifPermitted;

        public String targetPkg = "";
        // 補足メモ (v0.5.4)。競合で見送られた試行のやり直しなど、
        // 経路だけでは分からない事情を結果行に添えるために使う。
        public String note = "";
        public String launchResult = LAUNCH_NONE;
        // 対象アプリの起動を試した回数 (v0.4.7)。初回起動 + ポーリング中の
        // リトライの合計。既存セッションで完結した場合は 0。
        public int launchAttempts = 0;
        // 対象アプリ宛てのメディアボタン (再生) ブロードキャストを送ったか
        // (v0.4.8)。startActivity が届かない端末向けの、別経路の起動試行。
        public boolean mediaButtonSent = false;
        public boolean sessionFound = false;
        public long sessionFoundSec = -1;
        public boolean playSent = false;
        public boolean notified = false;
        public String result = "";
        // 再生確認型シーケンスの記録 (v0.4.9)。
        // confirmSec は「再生を送ってから実際に PLAYING を観測できるまで」の
        // 秒数 (既に再生中だった場合は 0、確認できなかった場合は -1 のまま)。
        // wakeAttempts は起こし試行の回数 (初回 + 起こし直し)。
        // lastStateLabel は最後に観測した対象セッションの状態の表示名で、
        // セッションが一度も現れなかった場合は「セッションなし」。
        public long confirmSec = -1;
        public int wakeAttempts = 0;
        public String lastStateLabel = "";
        // 検索から再生 (playFromSearch) を試した記録 (v0.5.0)。
        // searchPlayLabel は「前回の曲名で検索」か「おまかせ検索」。
        public int searchPlayCount = 0;
        public String searchPlayLabel = "";

        private Attempt(Context ctx, String route) {
            this.startedAtMs = System.currentTimeMillis();
            this.route = route;
            long savedAt = MusicSettings.getLastSavedAt(ctx);
            this.hasSavedState = savedAt > 0;
            this.savedPlaying = MusicSettings.wasLastPlaying(ctx);
            this.savedPkg = MusicSettings.getLastPkg(ctx);
            this.savedAgeSec = hasSavedState
                    ? Math.max(0, (startedAtMs - savedAt) / 1000) : -1;
            this.hasPrevState = MusicSettings.hasPrevBootState(ctx);
            this.prevPlaying = MusicSettings.wasPrevBootPlaying(ctx);
            this.prevPkg = MusicSettings.getPrevBootPkg(ctx);
            long prevAt = MusicSettings.getPrevBootSavedAt(ctx);
            this.prevAgeSec = hasPrevState && prevAt > 0 && prevAt <= startedAtMs
                    ? (startedAtMs - prevAt) / 1000 : -1;
            this.bootSeq = MusicSettings.getBootSeq(ctx);
            this.bootCountRaw = MusicSettings.currentBootCount(ctx);
            this.headlessBoot = MusicSettings.isHeadlessBoot(ctx);
            // v0.5.1: スナップショットがある場合は、前セッションで凍結された
            // 証拠 (生存確認・出力ロスト・画面オン) を診断に出す。ライブ値を
            // 出すと起動直後のハートビートで上書きされた新しい起動の時刻が
            // 混ざり、「画面オン最終: 最終保存の505分10秒後」のような
            // 実態と違う診断になっていた (2026-12-28 実機)。
            long aliveAt = hasPrevState
                    ? MusicSettings.getPrevBootAliveAt(ctx)
                    : MusicSettings.getLastAliveAt(ctx);
            long finalSavedAt = hasPrevState ? prevAt : savedAt;
            this.aliveGapSec = aliveAt > 0 && finalSavedAt > 0
                    ? Math.abs(finalSavedAt - aliveAt) / 1000 : -1;
            long noisyAt = hasPrevState
                    ? MusicSettings.getPrevBootNoisyAt(ctx)
                    : MusicSettings.getLastNoisyAt(ctx);
            this.hasNoisy = noisyAt > 0;
            this.noisyGapSec = hasNoisy && finalSavedAt > 0
                    ? (noisyAt - finalSavedAt) / 1000 : 0;
            long activeAt = hasPrevState
                    ? MusicSettings.getPrevBootActiveAt(ctx)
                    : MusicSettings.getLastActiveAt(ctx);
            this.hasActive = activeAt > 0;
            this.activeGapSec = hasActive && finalSavedAt > 0
                    ? (activeAt - finalSavedAt) / 1000 : 0;
            this.notifPermitted = ResumeNotifier.isPermissionGranted(ctx);
        }
    }

    /** 試行の記録を開始する (保存状態などのスナップショットを取る)。 */
    public static Attempt beginAttempt(Context ctx, String route) {
        return new Attempt(ctx.getApplicationContext(), route);
    }

    /** 試行が完了したので記録を保存する。 */
    public static void save(Context ctx, Attempt a) {
        if (ctx == null || a == null) return;
        try {
            JSONObject o = new JSONObject();
            o.put("t", a.startedAtMs);
            o.put("route", a.route);
            o.put("hasSaved", a.hasSavedState);
            o.put("savedPlaying", a.savedPlaying);
            o.put("savedPkg", a.savedPkg == null ? "" : a.savedPkg);
            o.put("savedAgeSec", a.savedAgeSec);
            o.put("hasPrev", a.hasPrevState);
            o.put("prevPlaying", a.prevPlaying);
            o.put("prevPkg", a.prevPkg == null ? "" : a.prevPkg);
            o.put("prevAgeSec", a.prevAgeSec);
            o.put("bootSeq", a.bootSeq);
            o.put("bootCountRaw", a.bootCountRaw);
            o.put("headless", a.headlessBoot);
            o.put("aliveGapSec", a.aliveGapSec);
            o.put("hasNoisy", a.hasNoisy);
            o.put("noisyGapSec", a.noisyGapSec);
            o.put("hasActive", a.hasActive);
            o.put("activeGapSec", a.activeGapSec);
            o.put("targetPkg", a.targetPkg == null ? "" : a.targetPkg);
            o.put("note", a.note == null ? "" : a.note);
            o.put("launch", a.launchResult);
            o.put("launchCount", a.launchAttempts);
            o.put("mediaButton", a.mediaButtonSent);
            o.put("found", a.sessionFound);
            o.put("foundSec", a.sessionFoundSec);
            o.put("play", a.playSent);
            o.put("confirmSec", a.confirmSec);
            o.put("wakeCount", a.wakeAttempts);
            o.put("lastState", a.lastStateLabel == null ? "" : a.lastStateLabel);
            o.put("searchPlay", a.searchPlayCount);
            o.put("searchLabel", a.searchPlayLabel == null ? "" : a.searchPlayLabel);
            o.put("notified", a.notified);
            o.put("notifPerm", a.notifPermitted);
            o.put("result", a.result == null ? "" : a.result);

            SharedPreferences p = prefs(ctx);
            JSONArray arr = loadArray(p);
            JSONArray next = new JSONArray();
            next.put(o);
            for (int i = 0; i < arr.length() && next.length() < MAX_ENTRIES; i++) {
                next.put(arr.get(i));
            }
            p.edit().putString(KEY_ENTRIES, next.toString()).apply();
        } catch (JSONException | RuntimeException ignored) {
            // ログが書けなくても再開処理には影響させない
        }
    }

    /**
     * 試行そのものが行われなかった (見送り) 場合の記録。
     * BootReceiver で保存状態のチェックに引っかかった場合などに使う。
     */
    public static void recordSkip(Context ctx, String route, String targetPkg, String reason) {
        Attempt a = beginAttempt(ctx, route);
        a.targetPkg = targetPkg == null ? "" : targetPkg;
        a.result = "見送り: " + reason;
        save(ctx, a);
    }

    /** 保存済みの記録をすべて消す (アプリ画面の「ログを削除」ボタン用、v0.4.2)。 */
    public static void clear(Context ctx) {
        if (ctx == null) return;
        prefs(ctx).edit().remove(KEY_ENTRIES).apply();
    }

    /** 保存済みの記録を新しい順にテキスト化する (アプリ画面表示用)。 */
    public static String formatForDisplay(Context ctx) {
        JSONArray arr = loadArray(prefs(ctx));
        if (arr.length() == 0) return "まだ記録がありません。";
        StringBuilder sb = new StringBuilder();
        SimpleDateFormat fmt = new SimpleDateFormat("M/d HH:mm:ss", Locale.JAPAN);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            if (i > 0) sb.append("\n");
            sb.append("―――\n");
            sb.append(fmt.format(new Date(o.optLong("t", 0))));
            sb.append("　").append(routeLabel(o.optString("route", ""))).append("\n");
            sb.append("結果: ").append(o.optString("result", ""));
            String note = o.optString("note", "");
            if (!note.isEmpty()) {
                sb.append(" (").append(note).append(")");
            }
            sb.append("\n");

            // 保存状態
            if (!o.optBoolean("hasSaved", false)) {
                sb.append("保存状態: 記録なし\n");
            } else {
                sb.append("保存状態: ");
                sb.append(o.optBoolean("savedPlaying", false)
                        ? "再生中だった" : "一時停止で終わっていた");
                String sp = o.optString("savedPkg", "");
                if (!sp.isEmpty()) {
                    sb.append(" (").append(MediaHub.labelFor(ctx, sp)).append(")");
                }
                long age = o.optLong("savedAgeSec", -1);
                if (age >= 0) {
                    sb.append("、保存から ").append(formatDuration(age));
                }
                sb.append("\n");
            }

            // 前セッションのスナップショット (v0.4.5)。
            // 現在の保存状態が起動直後の上書きを受けた後でも、
            // 「電源を切る前は再生中だった」ことがここで分かる。
            if (o.optBoolean("hasPrev", false)) {
                sb.append("電源を切る前の状態: ");
                sb.append(o.optBoolean("prevPlaying", false)
                        ? "再生中だった" : "一時停止で終わっていた");
                String pp = o.optString("prevPkg", "");
                if (!pp.isEmpty()) {
                    sb.append(" (").append(MediaHub.labelFor(ctx, pp)).append(")");
                }
                long pAge = o.optLong("prevAgeSec", -1);
                if (pAge >= 0) {
                    sb.append("、保存から ").append(formatDuration(pAge));
                } else {
                    sb.append(" (保存時刻が未来のため経過時間不明)");
                }
                sb.append("\n");
            }

            // 診断情報 (v0.4.6)。起動検出と電源断判定の材料をそのまま出す。
            // v0.4.5 以前の記録にはキーが無いので、その場合は行自体を出さない。
            if (o.has("bootSeq")) {
                sb.append("診断: 起動番号 ").append(o.optInt("bootSeq", 0));
                sb.append("、BOOT_COUNT ").append(o.optInt("bootCountRaw", -1));
                if (o.has("headless")) {
                    sb.append("、画面なし起動: ")
                            .append(o.optBoolean("headless", false) ? "はい" : "いいえ");
                }
                long gap = o.optLong("aliveGapSec", -1);
                if (gap >= 0) {
                    sb.append("、最終保存と生存確認の差 ").append(formatGap(gap));
                } else {
                    sb.append("、生存確認の記録なし");
                }
                // 電源断判定の信号 (v0.4.6 拡張分)。キーが無い古い記録では出さない。
                if (o.has("hasNoisy")) {
                    if (o.optBoolean("hasNoisy", false)) {
                        sb.append("、出力ロスト: 最終保存の")
                                .append(formatSignedGap(o.optLong("noisyGapSec", 0)));
                    } else {
                        sb.append("、出力ロスト記録なし");
                    }
                    if (o.optBoolean("hasActive", false)) {
                        sb.append("、画面オン最終: 最終保存の")
                                .append(formatSignedGap(o.optLong("activeGapSec", 0)));
                    } else {
                        sb.append("、画面オン記録なし");
                    }
                }
                sb.append("\n");
            }

            String target = o.optString("targetPkg", "");
            sb.append("再開先: ");
            sb.append(target.isEmpty() ? "(決まらなかった)" : MediaHub.labelFor(ctx, target));
            sb.append("\n");

            // アプリ起動: v0.4.7 からは試行回数も出す (複数回試した場合は
            // 「○回試みた」、結果は最後の試行のもの)。1回だけの場合は従来表示。
            int launchCount = o.optInt("launchCount", 0);
            sb.append("アプリ起動: ");
            if (launchCount > 1) {
                sb.append(launchCount).append("回試みた");
                String lr = o.optString("launch", LAUNCH_NONE);
                if (LAUNCH_OK.equals(lr)) {
                    sb.append(" (エラーなし)");
                } else if (LAUNCH_EXCEPTION.equals(lr)) {
                    sb.append(" (最後はエラー)");
                } else if (LAUNCH_NO_INTENT.equals(lr)) {
                    sb.append(" (起動方法が見つからない)");
                }
            } else {
                sb.append(launchLabel(o.optString("launch", LAUNCH_NONE)));
            }
            sb.append(" ／ セッション: ");
            if (o.optBoolean("found", false)) {
                long sec = o.optLong("foundSec", -1);
                sb.append("見つかった");
                if (sec >= 0) sb.append(" (約").append(sec).append("秒)");
            } else {
                sb.append("見つからなかった");
            }
            sb.append("\n");
            // メディアボタン送信 (v0.4.8)。キーが無い古い記録では出さない。
            if (o.has("mediaButton")) {
                sb.append("メディアボタン: ")
                        .append(o.optBoolean("mediaButton", false) ? "送った" : "送っていない");
                sb.append("\n");
            }
            sb.append("再生送信: ").append(o.optBoolean("play", false) ? "送った" : "していない");
            sb.append("\n");
            // 検索から再生 (v0.5.0)。キーが無い古い記録では出さない。
            if (o.has("searchPlay")) {
                int sc = o.optInt("searchPlay", 0);
                sb.append("検索から再生: ");
                if (sc > 0) {
                    sb.append("試した (").append(o.optString("searchLabel", ""))
                            .append("、").append(sc).append("回)");
                } else {
                    sb.append("試していない");
                }
                sb.append("\n");
            }
            // 再生確認 (v0.4.9)。キーが無い古い記録では出さない。
            if (o.has("confirmSec")) {
                long cSec = o.optLong("confirmSec", -1);
                sb.append("再生確認: ");
                if (cSec >= 0) {
                    sb.append("確認できた (約").append(cSec).append("秒)");
                } else {
                    sb.append("確認できなかった");
                }
                sb.append("\n");
                sb.append("起こし直し: ").append(o.optInt("wakeCount", 0)).append("回");
                String ls = o.optString("lastState", "");
                if (!ls.isEmpty()) {
                    sb.append("、最後の状態: ").append(ls);
                }
                sb.append("\n");
            }
            sb.append("保険通知: ");
            if (o.optBoolean("notified", false)) {
                sb.append("出した");
            } else if (!o.optBoolean("notifPerm", false)) {
                sb.append("出していない (通知の許可がありません)");
            } else {
                sb.append("出していない");
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    /**
     * 記録をすべてファイル出力用のテキストにする (v0.5.8)。
     * 写真では最新側が切れて全文を確認できないため、端末の外へ持ち出せるようにする。
     * 先頭に出力時点の情報 (アプリ版・出力日時・端末) を付ける。出力日時は
     * 「いま」の時計なので、起動直後の時計ずれの影響を受けない。
     */
    public static String formatForExport(Context ctx) {
        StringBuilder sb = new StringBuilder();
        sb.append("MusicDeck 再開ログ\n");
        sb.append("アプリのバージョン: ").append(UpdateChecker.currentVersion(ctx)).append("\n");
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.JAPAN);
        sb.append("出力日時: ").append(fmt.format(new Date())).append("\n");
        sb.append("端末: ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL).append("\n");
        sb.append("Android: ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("\n");
        sb.append(formatForDisplay(ctx));
        return sb.toString();
    }

    private static String routeLabel(String route) {
        if (ROUTE_BOOT.equals(route)) return "端末の起動時";
        if (ROUTE_LISTENER.equals(route)) return "アプリの接続時";
        if (ROUTE_NOTIFICATION.equals(route)) return "通知タップ";
        if (ROUTE_APP_OPEN.equals(route)) return "アプリを開いた時";
        if (ROUTE_WIDGET.equals(route)) return "ウィジェットのボタン";
        if (ROUTE_SCREEN_ON.equals(route)) return "画面がついた時";
        if (ROUTE_PLAY_BUTTON.equals(route)) return "再生ボタン";
        return route;
    }

    /** 経路の表示名を返す (LaunchPlayHelper の見送り記録で使う、v0.5.4)。 */
    public static String labelOf(String route) {
        return routeLabel(route == null ? "" : route);
    }

    private static String launchLabel(String launch) {
        // v0.3.3: 「起動した」と断定しない。startActivity が例外なく送れただけで、
        // 実際に相手アプリが前面に出た (セッションを作った) 保証はないため。
        // 成否の判断材料は「セッション」の項目と併せて読む。
        if (LAUNCH_OK.equals(launch)) return "起動を試みた (エラーなし)";
        if (LAUNCH_NO_INTENT.equals(launch)) return "起動できなかった (起動方法が見つからない)";
        if (LAUNCH_EXCEPTION.equals(launch)) return "起動できなかった (エラー)";
        return "起動していない (既存のセッションを使用)";
    }

    /** 差 (秒) の表示。「○○秒後」ではなく差分なので分秒表記にする。 */
    private static String formatGap(long sec) {
        if (sec < 60) return sec + "秒";
        long m = sec / 60;
        long s = sec % 60;
        return s > 0 ? m + "分" + s + "秒" : m + "分";
    }

    /** 符号付きの差 (秒) を「○秒前」「○秒後」で表す。 */
    private static String formatSignedGap(long sec) {
        if (sec == 0) return "同時";
        return formatGap(Math.abs(sec)) + (sec < 0 ? "前" : "後");
    }

    private static String formatDuration(long sec) {
        if (sec < 60) return sec + "秒後";
        if (sec < 3600) return (sec / 60) + "分後";
        long h = sec / 3600;
        long m = (sec % 3600) / 60;
        return m > 0 ? h + "時間" + m + "分後" : h + "時間後";
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static JSONArray loadArray(SharedPreferences p) {
        String raw = p.getString(KEY_ENTRIES, "");
        if (raw == null || raw.isEmpty()) return new JSONArray();
        try {
            return new JSONArray(raw);
        } catch (JSONException e) {
            return new JSONArray();
        }
    }
}
