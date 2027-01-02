package com.wellvil.musicdeckwidget;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;

/**
 * MusicDeck Widgetの設定と「最後の再生状態」の保存。
 * - 既定の音楽アプリ
 * - 起動時の自動再開 ON/OFF
 * - 音声割り込み後の自動再開 ON/OFF
 * - 「その他のアプリも対象にする」ON/OFF (v0.2.2、既定 OFF)
 * - 歌詞のタイミング調整オフセット (v0.3.2、-5.0〜+5.0秒、既定 0)
 * - 背景の不透明度 (v0.4.4、0〜100%、既定 100%。姉妹アプリ WeatherDeck と操作感を揃えた)
 * - 最後に再生していたか (起動時再開の判定用)
 * - 自分で一時停止した時刻 (見張り役の誤作動防止用)
 * - 起動時再開の保留フラグ (リスナーサービス接続時の保険用)
 * - アプリを開いた時の再開マーカー (v0.3.3、BootReceiver が立て MainActivity が消費する。
 *   リスナー接続時の保留フラグとは別に管理し、裏側の試行が失敗しても残るようにする)
 * - 前セッション最終状態のスナップショット (v0.4.5、prev_boot_* キー群)。
 *   「電源を切る前は再生中だったか」を壁時計に依存せず判定するためのもの。
 *   v0.4.6: 起動検出は BOOT_COUNT (この端末では取得できず -1 だった) をやめ、
 *   elapsedRealtime の逆行検出 + 自前の連番 boot_seq に置き換えた。
 *   あわせて生存確認ハートビート (last_alive_at) で「電源断直前の一時停止」を
 *   再生扱いにする救済を追加した
 */
public final class MusicSettings {

    private static final String PREFS = "music_settings";

    public static final String PKG_NONE = "";
    public static final String PKG_SPOTIFY = "com.spotify.music";
    public static final String PKG_AMAZON = "com.amazon.mp3";
    public static final String PKG_YT_MUSIC = "com.google.android.apps.youtube.music";

    private static final String KEY_DEFAULT_PKG = "default_pkg";
    private static final String KEY_BOOT_RESUME = "boot_resume";
    private static final String KEY_INTERRUPT_RESUME = "interrupt_resume";
    private static final String KEY_INCLUDE_OTHER_APPS = "include_other_apps";
    private static final String KEY_LYRICS_ENABLED = "lyrics_enabled";
    private static final String KEY_WIDE_LAYOUT = "wide_layout";   // 0=標準 1=オーバーラップ (v0.4.1)
    private static final String KEY_BG_ALPHA_PCT = "bg_alpha_pct"; // 背景の不透明度 % (v0.4.4)
    private static final String KEY_LYRICS_OFFSET_MS = "lyrics_offset_ms";
    private static final String KEY_LAST_PLAYING = "last_playing";
    private static final String KEY_LAST_PKG = "last_pkg";
    private static final String KEY_LAST_SAVED_AT = "last_saved_at";
    private static final String KEY_LAST_PLAYING_AT = "last_playing_at";
    private static final String KEY_LAST_PLAYING_PKG = "last_playing_pkg";
    // v0.5.0: 最後に再生していた曲 (電源断後の「検索から再生」のクエリ用)
    private static final String KEY_LAST_TRACK_TITLE = "last_track_title";
    private static final String KEY_LAST_TRACK_ARTIST = "last_track_artist";
    private static final String KEY_LAST_TRACK_PKG = "last_track_pkg";
    private static final String KEY_SELF_PAUSE_AT = "self_pause_at";
    private static final String KEY_PENDING_RESUME_AT = "pending_resume_at";
    private static final String KEY_OPEN_RESUME_AT = "open_resume_at";
    // v0.4.5: 前セッションのスナップショット用キー群
    private static final String KEY_PREV_BOOT_PLAYING = "prev_boot_playing";
    private static final String KEY_PREV_BOOT_PKG = "prev_boot_pkg";
    private static final String KEY_PREV_BOOT_SAVED_AT = "prev_boot_saved_at";
    private static final String KEY_PREV_BOOT_PLAYING_AT = "prev_boot_playing_at";
    private static final String KEY_PREV_BOOT_PLAYING_PKG = "prev_boot_playing_pkg";
    // v0.5.1: 電源断救済の証拠 (生存確認・画面オン・出力ロストの各時刻) も
    // スナップショットに含める。ライブ値のままだと、起動直後のハートビートが
    // 新しい起動の時刻で上書きした後に判定が読んでしまい、救済が永遠に
    // 発動しなかった (2026-12-28 の AI BOX 実機: 通常終了後の起動で
    // 「画面オン最終: 最終保存の505分10秒後」と出て見送りになった)。
    private static final String KEY_PREV_BOOT_ALIVE_AT = "prev_boot_alive_at";
    private static final String KEY_PREV_BOOT_ACTIVE_AT = "prev_boot_active_at";
    private static final String KEY_PREV_BOOT_NOISY_AT = "prev_boot_noisy_at";
    // v0.4.6: 自前の起動連番 (boot_seq) ベースの起動検出用キー群。
    // BOOT_COUNT は AI BOX 実機で取得できなかった (-1) ため使わない。
    private static final String KEY_BOOT_SEQ = "boot_seq";
    private static final String KEY_LAST_SEEN_ELAPSED = "last_seen_elapsed";
    private static final String KEY_PREV_BOOT_SNAPSHOT_SEQ = "prev_boot_snapshot_seq";
    private static final String KEY_PREV_BOOT_CONSUMED_SEQ = "prev_boot_consumed_seq";
    private static final String KEY_BOOT_EVALUATED_SEQ = "boot_evaluated_seq";
    private static final String KEY_BOOT_EVALUATED_AT = "boot_evaluated_at";
    private static final String KEY_LAST_ALIVE_AT = "last_alive_at";
    private static final String KEY_LAST_ACTIVE_AT = "last_active_at";
    private static final String KEY_LAST_NOISY_AT = "last_noisy_at";
    // v0.5.3: 「画面なしで起動した起動」と「画面オン再開を実行済みの起動」の連番。
    // リモートエンジンスタートでは AI BOX が先に起動し、ナビ画面 (音声の
    // 出力先) は10分近く後から起動することがある (2026-12-30 ユーザー報告)。
    // 起動直後の再開試行は出力先が無くて失敗するため、画面がついた時点で
    // 再開をやり直す。その対象を「画面なしで始まった起動」に限るための記録。
    private static final String KEY_HEADLESS_BOOT_SEQ = "headless_boot_seq";
    private static final String KEY_SCREEN_RESUME_SEQ = "screen_resume_seq";
    // v0.5.4: 起動系の再開試行が「別の再開処理が実行中」で見送られた場合の
    // やり直し予約。実行中の処理が終わった時点で LaunchPlayHelper が
    // 1回だけ再試行するために、見送られた経路を boot_seq と一緒に残す。
    private static final String KEY_GUARD_RETRY_SEQ = "guard_retry_seq";
    private static final String KEY_GUARD_RETRY_ROUTE = "guard_retry_route";
    private static final String KEY_GUARD_RETRY_TARGET = "guard_retry_target";

    /** 起動時再開を認める保存状態の鮮度 (12時間)。 */
    public static final long LAST_STATE_FRESH_MS = 12L * 60 * 60 * 1000;
    /**
     * 「電源断直前の一時停止」を再生扱いにする際の二次条件:
     * 画面オン最終確認 (last_active_at) と一時停止の保存時刻の差の上限 (v0.4.6)。
     * 一時停止の遅延保存 (20秒) とハートビート間隔 (60秒) より余裕を持たせた値。
     */
    public static final long POWER_CUT_ACTIVE_GAP_MS = 180_000;
    /**
     * 一次条件 (出力先ロスト) の時間窓 (v0.4.6): AUDIO_BECOMING_NOISY の
     * 受信時刻が、一時停止の保存時刻のこの範囲内にあれば「出力先が抜けて
     * 自動一時停止した」とみなす。下限側は遅延保存 (20秒) を見込んだ値、
     * 上限側は保存後に抜けたケースも拾えるよう余裕を持たせた値。
     */
    public static final long NOISY_BEFORE_SAVE_MS = 30_000;
    public static final long NOISY_AFTER_SAVE_MS = 120_000;
    /** 起動時評価の重複とみなす間隔 (BOOT_COMPLETED と QUICKBOOT の二重発火対策)。 */
    private static final long BOOT_EVAL_DEDUP_MS = 180_000;
    /** 起動時再開の保留フラグが有効な時間 (15分)。 */
    public static final long PENDING_RESUME_FRESH_MS = 15L * 60 * 1000;

    private MusicSettings() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // ---- 既定アプリ ----

    public static String getDefaultPkg(Context ctx) {
        return prefs(ctx).getString(KEY_DEFAULT_PKG, PKG_NONE);
    }

    public static void setDefaultPkg(Context ctx, String pkg) {
        prefs(ctx).edit().putString(KEY_DEFAULT_PKG, pkg == null ? PKG_NONE : pkg).apply();
    }

    // ---- 自動再開トグル ----

    public static boolean isBootResumeEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_BOOT_RESUME, true);
    }

    public static void setBootResumeEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_BOOT_RESUME, enabled).apply();
    }

    public static boolean isInterruptResumeEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_INTERRUPT_RESUME, true);
    }

    public static void setInterruptResumeEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_INTERRUPT_RESUME, enabled).apply();
    }

    // ---- 対象セッションの限定 (v0.2.2) ----

    /**
     * 「音楽アプリ」とみなす既知のパッケージ一覧。
     * ニュース読み上げや動画系など、これ以外のアプリのセッションは
     * (トグル OFF の間) 表示・操作・保存・自動再開の対象にしない。
     */
    public static final String[] KNOWN_MUSIC_PKGS = {
            "com.spotify.music",                          // Spotify
            "com.amazon.mp3",                             // Amazon Music
            "com.google.android.apps.youtube.music",      // YouTube Music
            "com.apple.android.music",                    // Apple Music
            "com.maxmpz.audioplayer",                     // Poweramp
            "jp.co.cyberagent.awa",                       // AWA
            "jp.linecorp.linmusic",                       // LINE MUSIC
            "jp.co.rakuten.music",                        // 楽天ミュージック
            "deezer.android.app",                         // Deezer
            "com.aspiro.tidal",                           // TIDAL
            "com.soundcloud.android",                     // SoundCloud
            "jp.radiko.Player",                           // radiko
    };

    public static boolean isKnownMusicPkg(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        for (String known : KNOWN_MUSIC_PKGS) {
            if (known.equals(pkg)) return true;
        }
        return false;
    }

    /** 「その他のアプリも対象にする」トグル (既定 OFF)。 */
    public static boolean isIncludeOtherAppsEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_INCLUDE_OTHER_APPS, false);
    }

    public static void setIncludeOtherAppsEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_INCLUDE_OTHER_APPS, enabled).apply();
    }

    /**
     * そのパッケージのセッションを対象にしてよいか。
     * - トグル ON の時は全アプリが対象 (従来動作)
     * - 既定アプリはリストに無くても常に対象
     * - それ以外は既知の音楽アプリのみ対象
     */
    public static boolean isTargetPkg(Context ctx, String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        if (ctx != null && isIncludeOtherAppsEnabled(ctx)) return true;
        if (ctx != null && pkg.equals(getDefaultPkg(ctx))) return true;
        return isKnownMusicPkg(pkg);
    }

    // ---- 歌詞表示 (v0.3.0) ----

    /** 「歌詞を表示する」トグル (既定 ON)。OFF の時は取得も表示もしない。 */
    public static boolean isLyricsEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_LYRICS_ENABLED, true);
    }

    public static void setLyricsEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_LYRICS_ENABLED, enabled).apply();
    }

    // ---- ワイド表示のパターン (v0.4.1) ----

    /**
     * ワイド (4x2) ウィジェットの表示パターン。
     * 0=標準 (ジャケ写の右にボタン列)、1=オーバーラップ
     * (ジャケ写を大きくし、ボタンをジャケ写の下部に重ね、歌詞を2行表示)。
     */
    public static int getWideLayout(Context ctx) {
        int v = prefs(ctx).getInt(KEY_WIDE_LAYOUT, 0);
        return (v == 1) ? 1 : 0;
    }

    public static void setWideLayout(Context ctx, int layout) {
        prefs(ctx).edit().putInt(KEY_WIDE_LAYOUT, layout == 1 ? 1 : 0).apply();
    }

    // ---- 背景の不透明度 (v0.4.4) ----

    /**
     * ウィジェット背景の不透明度 (0〜100%、既定 100%)。
     * WeatherDeck の「背景の不透明度」スライダーと同じキー名・範囲・既定値で、
     * 3アプリの操作感を揃える。描画は MusicUpdater が角丸 Bitmap に変換して行う。
     */
    public static int getBgAlphaPct(Context ctx) {
        int pct = prefs(ctx).getInt(KEY_BG_ALPHA_PCT, 100);
        if (pct < 0) return 0;
        if (pct > 100) return 100;
        return pct;
    }

    public static void setBgAlphaPct(Context ctx, int pct) {
        if (pct < 0) pct = 0;
        if (pct > 100) pct = 100;
        prefs(ctx).edit().putInt(KEY_BG_ALPHA_PCT, pct).apply();
    }

    // ---- 歌詞のタイミング調整 (v0.3.2) ----

    /** タイミング調整の範囲と刻み (ミリ秒)。 */
    public static final int LYRICS_OFFSET_MIN_MS = -5_000;
    public static final int LYRICS_OFFSET_MAX_MS = 5_000;
    public static final int LYRICS_OFFSET_STEP_MS = 500;

    /**
     * 歌詞のタイミング調整オフセット (ミリ秒、既定 0)。
     * 現在行の計算は「再生位置 + オフセット」で行う。
     * プラスで歌詞が早く切り替わり、マイナスで遅く切り替わる。
     */
    public static int getLyricsOffsetMs(Context ctx) {
        int ms = prefs(ctx).getInt(KEY_LYRICS_OFFSET_MS, 0);
        return clampLyricsOffset(ms);
    }

    public static void setLyricsOffsetMs(Context ctx, int ms) {
        prefs(ctx).edit().putInt(KEY_LYRICS_OFFSET_MS, clampLyricsOffset(ms)).apply();
    }

    public static int clampLyricsOffset(int ms) {
        if (ms < LYRICS_OFFSET_MIN_MS) return LYRICS_OFFSET_MIN_MS;
        if (ms > LYRICS_OFFSET_MAX_MS) return LYRICS_OFFSET_MAX_MS;
        return ms;
    }

    // ---- 起動検出 (v0.4.6: 自前の連番 boot_seq) ----

    /**
     * Settings.Global.BOOT_COUNT の生値を返す (診断ログ専用)。
     * v0.4.5 では再開判定に使っていたが、AI BOX 実機では -1 (取得不可) で
     * 判定が一切発動しなかったことが判明した (2026-12-25 実機ログに
     * 「電源を切る前の状態」行が出ず、起動時ログが2件並んだ)。
     * v0.4.6 以降、判定ロジックはこの値に一切依存しない。
     */
    public static int currentBootCount(Context ctx) {
        try {
            return Settings.Global.getInt(
                    ctx.getApplicationContext().getContentResolver(),
                    Settings.Global.BOOT_COUNT, -1);
        } catch (RuntimeException e) {
            return -1;
        }
    }

    /** 自前の起動連番 (再起動を検出するたびに +1 される永続カウンタ)。 */
    public static int getBootSeq(Context ctx) {
        return prefs(ctx).getInt(KEY_BOOT_SEQ, 0);
    }

    /**
     * 再起動の検出と、前セッション最終状態のスナップショット取得 (v0.4.6)。
     *
     * 検出方法: 保存や評価のたびに、その時点の SystemClock.elapsedRealtime() を
     * last_seen_elapsed に記録しておく。elapsedRealtime は起動からの経過時間
     * なので、再起動すると小さい値に戻る。「現在の elapsed が記録値より小さい」
     * 場合は再起動があったとみなし、boot_seq を +1 する。
     * プロセス再起動やアプリ更新では elapsed は逆行しないので誤発しない。
     *
     * 再起動を検出したら、上書きされる前に現在の保存状態 (= 前セッションの
     * 最終状態) を prev_boot_* キー群へスナップショットし、取った起動の
     * boot_seq を prev_boot_snapshot_seq に記録する。
     *
     * 呼び出し元: saveLastState の冒頭 (上書き前) と BootReceiver の評価開始時
     * (最初の保存より先に評価が走っても取り込めるように)。ハートビートと
     * 候補判定の入口からも呼ばれ、冪等 (同じ起動では2回目以降は何もしない)。
     * 初回起動 (記録が無い場合) はスナップショットを作らず初期化だけする。
     */
    public static void ensureSnapshotForNewBoot(Context ctx) {
        SharedPreferences p = prefs(ctx);
        long nowElapsed = SystemClock.elapsedRealtime();
        long lastSeen = p.getLong(KEY_LAST_SEEN_ELAPSED, -1);
        if (lastSeen < 0) {
            // 初回: 再起動かどうか判断する材料が無いので初期化だけする
            SharedPreferences.Editor e = p.edit()
                    .putLong(KEY_LAST_SEEN_ELAPSED, nowElapsed);
            if (!p.contains(KEY_BOOT_SEQ)) e.putInt(KEY_BOOT_SEQ, 0);
            e.commit();
            return;
        }
        if (nowElapsed >= lastSeen) {
            // 再起動なし。観測した elapsed を更新するだけ
            if (nowElapsed != lastSeen) {
                p.edit().putLong(KEY_LAST_SEEN_ELAPSED, nowElapsed).commit();
            }
            return;
        }
        // 再起動を検出した: 連番を進め、前セッションの最終状態を退避する
        int seq = p.getInt(KEY_BOOT_SEQ, 0) + 1;
        SharedPreferences.Editor e = p.edit()
                .putInt(KEY_BOOT_SEQ, seq)
                .putLong(KEY_LAST_SEEN_ELAPSED, nowElapsed)
                .putInt(KEY_PREV_BOOT_SNAPSHOT_SEQ, seq);
        long prevSavedAt = p.getLong(KEY_LAST_SAVED_AT, 0);
        if (prevSavedAt > 0) {
            e.putBoolean(KEY_PREV_BOOT_PLAYING, p.getBoolean(KEY_LAST_PLAYING, false))
                    .putString(KEY_PREV_BOOT_PKG, p.getString(KEY_LAST_PKG, ""))
                    .putLong(KEY_PREV_BOOT_SAVED_AT, prevSavedAt)
                    .putLong(KEY_PREV_BOOT_PLAYING_AT, p.getLong(KEY_LAST_PLAYING_AT, 0))
                    .putString(KEY_PREV_BOOT_PLAYING_PKG,
                            p.getString(KEY_LAST_PLAYING_PKG, ""))
                    // v0.5.1: 電源断救済の証拠も前セッションの値で凍結する
                    .putLong(KEY_PREV_BOOT_ALIVE_AT, p.getLong(KEY_LAST_ALIVE_AT, 0))
                    .putLong(KEY_PREV_BOOT_ACTIVE_AT, p.getLong(KEY_LAST_ACTIVE_AT, 0))
                    .putLong(KEY_PREV_BOOT_NOISY_AT, p.getLong(KEY_LAST_NOISY_AT, 0));
        } else {
            // 前セッションの記録自体が無いなら、古いスナップショットを残さない
            e.remove(KEY_PREV_BOOT_PLAYING)
                    .remove(KEY_PREV_BOOT_PKG)
                    .remove(KEY_PREV_BOOT_SAVED_AT)
                    .remove(KEY_PREV_BOOT_PLAYING_AT)
                    .remove(KEY_PREV_BOOT_PLAYING_PKG)
                    .remove(KEY_PREV_BOOT_ALIVE_AT)
                    .remove(KEY_PREV_BOOT_ACTIVE_AT)
                    .remove(KEY_PREV_BOOT_NOISY_AT);
        }
        e.commit();
    }

    // ---- 生存確認ハートビート (v0.4.6) ----

    /**
     * 生存確認 (last_alive_at) を現在時刻で更新する。
     * MediaListenerService が 60 秒ごとに呼ぶ。「その時刻までプロセスが
     * 生きていた」ことの最後の証拠になる。
     * あわせて、画面がオン (PowerManager.isInteractive) の時だけ
     * last_active_at も更新する。エンジンオフ後はアクセサリー電源で
     * プロセスが生き続けても車側ディスプレイは止まるため、「生きている」
     * だけでは電源断のタイミングを測れない。画面オンの最終確認時刻が、
     * 電源断直前の一時停止かどうかの二次判定材料になる
     * ({@link #powerCutCandidate})。
     * 起動検出もあわせて行い、elapsed の観測を絶やさないようにする。
     */
    public static void recordHeartbeat(Context ctx) {
        ensureSnapshotForNewBoot(ctx);
        SharedPreferences.Editor e = prefs(ctx).edit()
                .putLong(KEY_LAST_ALIVE_AT, System.currentTimeMillis());
        try {
            PowerManager pm = (PowerManager) ctx.getApplicationContext()
                    .getSystemService(Context.POWER_SERVICE);
            if (pm != null && pm.isInteractive()) {
                e.putLong(KEY_LAST_ACTIVE_AT, System.currentTimeMillis());
            }
        } catch (RuntimeException ignored) {
            // 画面状態が取れなくても生存確認だけは残す
        }
        e.commit();
    }

    /** 最後に生存確認できた時刻 (無ければ 0)。 */
    public static long getLastAliveAt(Context ctx) {
        return prefs(ctx).getLong(KEY_LAST_ALIVE_AT, 0);
    }

    /** 最後に「画面オン」を確認できた時刻 (無ければ 0)。 */
    public static long getLastActiveAt(Context ctx) {
        return prefs(ctx).getLong(KEY_LAST_ACTIVE_AT, 0);
    }

    // ---- 画面なし起動の記録と、画面オン再開の実行管理 (v0.5.3) ----

    /** いま画面がついているか (PowerManager.isInteractive)。取れなければ false。 */
    public static boolean isScreenOn(Context ctx) {
        try {
            PowerManager pm = (PowerManager) ctx.getApplicationContext()
                    .getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isInteractive();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * 起動直後の評価タイミングで画面が消えていたら、「画面なしで始まった
     * 起動」として現在の boot_seq を記録する。BootReceiver の評価開始時と
     * リスナーサービス接続時から呼ばれ、同じ起動では冪等。
     * リモートエンジンスタートのように、端末の起動と車側ディスプレイ
     * (音声の出力先) の起動が大幅にずれるケースを判別するためのもの。
     */
    public static void markHeadlessBootIfScreenOff(Context ctx) {
        ensureSnapshotForNewBoot(ctx);
        if (isScreenOn(ctx)) return;
        SharedPreferences p = prefs(ctx);
        int seq = p.getInt(KEY_BOOT_SEQ, 0);
        if (seq > 0 && p.getInt(KEY_HEADLESS_BOOT_SEQ, -1) != seq) {
            p.edit().putInt(KEY_HEADLESS_BOOT_SEQ, seq).commit();
        }
    }

    /** 今回の起動が「画面なしで始まった起動」として記録されているか。 */
    public static boolean isHeadlessBoot(Context ctx) {
        SharedPreferences p = prefs(ctx);
        int seq = p.getInt(KEY_BOOT_SEQ, 0);
        return seq > 0 && p.getInt(KEY_HEADLESS_BOOT_SEQ, -1) == seq;
    }

    /**
     * 画面オン再開を今回の起動でまだ実行していなければ「実行済み」にして
     * true を返す (1起動につき1回だけ)。画面のオン・オフが繰り返されても
     * 再開試行が何度も走らないためのゲート。
     */
    public static boolean tryConsumeScreenResume(Context ctx) {
        SharedPreferences p = prefs(ctx);
        int seq = p.getInt(KEY_BOOT_SEQ, 0);
        if (seq <= 0) return false;
        if (p.getInt(KEY_SCREEN_RESUME_SEQ, -1) == seq) return false;
        p.edit().putInt(KEY_SCREEN_RESUME_SEQ, seq).commit();
        return true;
    }

    // ---- 競合で見送られた起動系試行のやり直し予約 (v0.5.4) ----

    /**
     * 起動系の再開試行が同時実行ガードで見送られた時に、その経路を
     * 予約として残す。同じ起動では最初の1件だけを残す (起動時→接続時→
     * 画面オンの順に発火する想定で、最初の見送りを優先する)。
     * 2026-12-31 の AI BOX 実機では、起動時と接続時の試行が両方とも
     * 「別の再開処理が実行中」で見送られ、そのまま自動再開の機会が
     * 失われた。実行中の処理が終わった時点で1回だけやり直すための予約。
     */
    public static void markGuardRetry(Context ctx, String route) {
        markGuardRetry(ctx, route, "");
    }

    /**
     * やり直し予約に、見送られた試行の再開先も一緒に残す (v0.5.9)。
     * v0.5.8 までは経路だけを残し、やり直し時に候補を再判定していた
     * ため、試行中に保存状態が上書きされると候補が消えて、やり直しが
     * 無言で止まることがあった (2027-01-02 の実機ログで判明)。
     */
    public static void markGuardRetry(Context ctx, String route, String targetPkg) {
        if (route == null || route.isEmpty()) return;
        SharedPreferences p = prefs(ctx);
        int seq = p.getInt(KEY_BOOT_SEQ, 0);
        if (seq <= 0) return;
        if (p.getInt(KEY_GUARD_RETRY_SEQ, -1) == seq) return;
        p.edit().putInt(KEY_GUARD_RETRY_SEQ, seq)
                .putString(KEY_GUARD_RETRY_ROUTE, route)
                .putString(KEY_GUARD_RETRY_TARGET, targetPkg == null ? "" : targetPkg)
                .commit();
    }

    /**
     * やり直し予約が今回の起動のものとして残っていれば、経路を返して
     * 予約を消す。無ければ null。消費は1回限りなので、やり直した試行が
     * 再び見送られても予約は復活せず、ループにはならない。
     */
    public static String consumeGuardRetry(Context ctx) {
        SharedPreferences p = prefs(ctx);
        int seq = p.getInt(KEY_BOOT_SEQ, 0);
        if (seq <= 0 || p.getInt(KEY_GUARD_RETRY_SEQ, -1) != seq) return null;
        String route = p.getString(KEY_GUARD_RETRY_ROUTE, "");
        p.edit().remove(KEY_GUARD_RETRY_SEQ)
                .remove(KEY_GUARD_RETRY_ROUTE)
                .commit();
        return route == null || route.isEmpty() ? null : route;
    }

    /**
     * 予約と一緒に残した再開先を取り出す (v0.5.9)。
     * {@link #consumeGuardRetry} の直後に呼ぶ前提で、こちらも消費式。
     * 予約が無い・古い形式 (再開先なし) の場合は空文字を返す。
     */
    public static String consumeGuardRetryTarget(Context ctx) {
        SharedPreferences p = prefs(ctx);
        String target = p.getString(KEY_GUARD_RETRY_TARGET, "");
        p.edit().remove(KEY_GUARD_RETRY_TARGET).commit();
        return target == null ? "" : target;
    }

    // ---- 音声出力先ロストの記録 (v0.4.6) ----

    /**
     * AUDIO_BECOMING_NOISY (音声出力が抜けた通知) の受信時刻を記録する。
     * MediaListenerService が受信時に呼ぶ。エンジンオフで車側ディスプレイ
     * (音声の出力先) が止まるとこの通知が飛び、プレーヤーが自動で
     * 一時停止するのが典型パターン。その時刻が「電源を切る前は再生中
     * だった」ことの一次証拠になる ({@link #powerCutCandidate})。
     */
    public static void recordNoisy(Context ctx) {
        prefs(ctx).edit()
                .putLong(KEY_LAST_NOISY_AT, System.currentTimeMillis())
                .commit();
    }

    /** 最後に音声出力先ロストを検出した時刻 (無ければ 0)。 */
    public static long getLastNoisyAt(Context ctx) {
        return prefs(ctx).getLong(KEY_LAST_NOISY_AT, 0);
    }

    // ---- 最後の再生状態 ----

    /**
     * 再生状態が変わるたびに MediaHub から呼ばれる。
     * v0.4.3: apply() (非同期) から commit() (同期) に変更した。
     * 車載機は電源が突然落ちるため、apply() の書き込みがストレージへ
     * 届く前に電源が切れると「再生中だった」記録ごと消えてしまう
     * (2026-12-25 の AI BOX 実機: 再生を確認したのに起動時ログが
     * 「記録なし」だった)。状態変化のたびの小さな書き込みなので同期でも問題ない。
     *
     * v0.4.5: 保存の冒頭で、この起動で初めての保存なら、上書きする前に
     * 現在の保存状態 (= 前セッションの最終状態) を prev_boot_* キー群へ
     * スナップショットする。
     * v0.4.6: スナップショット取得は共通ヘルパー ensureSnapshotForNewBoot に
     * 集約した (起動検出は BOOT_COUNT ではなく elapsedRealtime の逆行で
     * 行う)。保存のたびに呼ばれるので、起動直後の上書きより必ず先に
     * スナップショットが取れる。
     */
    public static void saveLastState(Context ctx, boolean playing, String pkg) {
        ensureSnapshotForNewBoot(ctx);
        SharedPreferences p = prefs(ctx);
        SharedPreferences.Editor e = p.edit();
        e.putBoolean(KEY_LAST_PLAYING, playing)
                .putString(KEY_LAST_PKG, pkg == null ? "" : pkg)
                .putLong(KEY_LAST_SAVED_AT, System.currentTimeMillis());
        if (playing) {
            // 「最後に再生中だった」記録は別に残す (v0.3.6)。
            // 起動直後に一時停止セッションが現れて保存状態を上書きしても、
            // 再開判定で「電源を切る前は再生中だった」ことを取り戻せるように。
            e.putLong(KEY_LAST_PLAYING_AT, System.currentTimeMillis())
                    .putString(KEY_LAST_PLAYING_PKG, pkg == null ? "" : pkg);
        }
        e.commit();
    }

    /** 最後に「再生中」と保存した時刻 (無ければ 0)。 */
    public static long getLastPlayingAt(Context ctx) {
        return prefs(ctx).getLong(KEY_LAST_PLAYING_AT, 0);
    }

    /** 最後に「再生中」と保存したアプリ (無ければ空)。 */
    public static String getLastPlayingPkg(Context ctx) {
        return prefs(ctx).getString(KEY_LAST_PLAYING_PKG, "");
    }

    /**
     * 最後に再生していた曲を記録する (v0.5.0)。
     * 電源断後に音楽アプリが「再生する対象が選ばれていない」状態で
     * 立ち上がった場合、通常の再生送信が効かないため、前回の曲名で
     * 検索して再生する起こし方 (LaunchPlayHelper の playFromSearch) の
     * クエリに使う。タイトルが空の観測では上書きしない。
     * 電源断対策として saveLastState と同じく commit() で同期保存する。
     */
    public static void saveLastTrack(Context ctx, String pkg, String title, String artist) {
        if (title == null || title.trim().isEmpty()) return;
        prefs(ctx).edit()
                .putString(KEY_LAST_TRACK_PKG, pkg == null ? "" : pkg)
                .putString(KEY_LAST_TRACK_TITLE, title)
                .putString(KEY_LAST_TRACK_ARTIST, artist == null ? "" : artist)
                .commit();
    }

    /** 最後に再生していた曲のタイトル (無ければ空)。 */
    public static String getLastTrackTitle(Context ctx) {
        return prefs(ctx).getString(KEY_LAST_TRACK_TITLE, "");
    }

    /** 最後に再生していた曲のアーティスト (無ければ空)。 */
    public static String getLastTrackArtist(Context ctx) {
        return prefs(ctx).getString(KEY_LAST_TRACK_ARTIST, "");
    }

    /** 最後に再生していた曲のアプリ (無ければ空)。 */
    public static String getLastTrackPkg(Context ctx) {
        return prefs(ctx).getString(KEY_LAST_TRACK_PKG, "");
    }

    public static boolean wasLastPlaying(Context ctx) {
        return prefs(ctx).getBoolean(KEY_LAST_PLAYING, false);
    }

    public static String getLastPkg(Context ctx) {
        return prefs(ctx).getString(KEY_LAST_PKG, "");
    }

    public static long getLastSavedAt(Context ctx) {
        return prefs(ctx).getLong(KEY_LAST_SAVED_AT, 0);
    }

    /** 保存状態が「再生中」で、かつ鮮度内か。 */
    public static boolean hasFreshPlayingState(Context ctx) {
        if (!wasLastPlaying(ctx)) return false;
        long at = getLastSavedAt(ctx);
        return at > 0 && System.currentTimeMillis() - at <= LAST_STATE_FRESH_MS;
    }

    // ---- 前セッションのスナップショット (v0.4.5、v0.4.6 で boot_seq 化) ----

    /** 今回の起動で取られたスナップショットが存在するか。 */
    public static boolean hasPrevBootState(Context ctx) {
        SharedPreferences p = prefs(ctx);
        if (p.getLong(KEY_PREV_BOOT_SAVED_AT, 0) <= 0) return false;
        // 今回の起動 (現在の boot_seq) で取られたものだけを有効とする。
        // 前回起動で取られたままの古いスナップショットを「直前の電源オフ前の
        // 状態」と取り違えないため。
        return p.getInt(KEY_PREV_BOOT_SNAPSHOT_SEQ, -1) == p.getInt(KEY_BOOT_SEQ, 0);
    }

    /** 前セッションの最終状態が「再生中」だったか。 */
    public static boolean wasPrevBootPlaying(Context ctx) {
        return prefs(ctx).getBoolean(KEY_PREV_BOOT_PLAYING, false);
    }

    /** 前セッションの最終状態のアプリ (無ければ空)。 */
    public static String getPrevBootPkg(Context ctx) {
        return prefs(ctx).getString(KEY_PREV_BOOT_PKG, "");
    }

    /** 前セッションの最終状態が保存された時刻 (無ければ 0)。 */
    public static long getPrevBootSavedAt(Context ctx) {
        return prefs(ctx).getLong(KEY_PREV_BOOT_SAVED_AT, 0);
    }

    /** 前セッションで最後に「再生中」と記録した時刻 (無ければ 0)。 */
    public static long getPrevBootPlayingAt(Context ctx) {
        return prefs(ctx).getLong(KEY_PREV_BOOT_PLAYING_AT, 0);
    }

    /** 前セッションで最後に「再生中」と記録したアプリ (無ければ空)。 */
    public static String getPrevBootPlayingPkg(Context ctx) {
        return prefs(ctx).getString(KEY_PREV_BOOT_PLAYING_PKG, "");
    }

    /** 前セッションの最後の生存確認時刻 (スナップショット、無ければ 0、v0.5.1)。 */
    public static long getPrevBootAliveAt(Context ctx) {
        return prefs(ctx).getLong(KEY_PREV_BOOT_ALIVE_AT, 0);
    }

    /** 前セッションで最後に「画面オン」を確認した時刻 (スナップショット、無ければ 0、v0.5.1)。 */
    public static long getPrevBootActiveAt(Context ctx) {
        return prefs(ctx).getLong(KEY_PREV_BOOT_ACTIVE_AT, 0);
    }

    /** 前セッションで最後に出力ロストを検出した時刻 (スナップショット、無ければ 0、v0.5.1)。 */
    public static long getPrevBootNoisyAt(Context ctx) {
        return prefs(ctx).getLong(KEY_PREV_BOOT_NOISY_AT, 0);
    }

    /**
     * 起動時再開の候補アプリを返す (再開すべきでなければ null)。
     * アプリを開いた時・通知タップ・リスナー接続時の経路から使う、副作用のない版。
     * スナップショットの消費は行わない (各経路が持つ一回限りのゲート
     * ― 保留マーカーや保留フラグ ― で多重実行を防ぐ)。
     */
    public static String resumeCandidatePkg(Context ctx) {
        return resumeCandidateInternal(ctx, false);
    }

    /**
     * BootReceiver (起動時評価) 専用の候補判定。
     * 前セッションのスナップショットから候補を返す場合は、その場で
     * 「この起動では消費済み」と記録し、同じ起動中に二度は返さない。
     * (MainActivity 側の「アプリを開いた時の再開」は openResumePending
     * マーカーで管理され、この消費とは切り離されている:
     * そちらは {@link #resumeCandidatePkg} を使うので影響を受けない)
     */
    public static String resumeCandidatePkgForBoot(Context ctx) {
        return resumeCandidateInternal(ctx, true);
    }

    /**
     * 候補判定の本体 (v0.4.6 で boot_seq ベースに作り替え)。
     *
     * 1. 現在の保存状態が「再生中」で鮮度内なら、そのアプリが候補 (従来どおり)。
     * 2. 前セッションのスナップショット (今回の起動で取られたもの) で判定する。
     *    起動直後に復元セッションが一時停止で保存状態を上書きしても (2026-12-24 実機)、
     *    スナップショットには「電源を切る前の最終状態」が残っている。
     *    - スナップショットが「再生中」ならそのアプリが候補。
     *      ユーザーが自分で一時停止してから電源を切った場合はスナップショットも
     *      「一時停止」になるので候補にしない (従来の正しい挙動)。
     *    - スナップショットが「一時停止」でも、電源断直前の一時停止とみられる
     *      場合は再生扱いにして救済する ({@link #powerCutCandidate}、v0.4.6)。
     *    - 鮮度 (12時間) チェックは、スナップショットの saved_at が現在時刻以下の
     *      時だけ行う。saved_at が現在時刻より未来 = 起動直後の時計が巻き戻って
     *      いた (2026-12-25 の AI BOX 実機では起動直後に 6月4日と表示された) 場合は
     *      経過時間が測れないので、年齢不明として候補を認める。
     *    - bootRoute の時は、候補を返したらこの起動での消費済みを記録する。
     *
     * v0.4.5 にあった「BOOT_COUNT が取得できない場合の壁時計フォールバック」は
     * 廃止した。boot_seq 方式ではスナップショットが端末によらず必ず取れる
     * (saveLastState と BootReceiver の両方が ensureSnapshotForNewBoot を
     * 先に呼ぶ) ため、上書き救済の役割はスナップショットが担う。
     */
    private static String resumeCandidateInternal(Context ctx, boolean bootRoute) {
        ensureSnapshotForNewBoot(ctx);
        if (hasFreshPlayingState(ctx)) {
            String pkg = getLastPkg(ctx);
            return pkg == null || pkg.isEmpty() ? null : pkg;
        }
        SharedPreferences p = prefs(ctx);
        // 今回の起動で取られたスナップショットだけを信用する。
        if (!hasPrevBootState(ctx)) return null;
        int seq = p.getInt(KEY_BOOT_SEQ, 0);
        boolean consumed = p.getInt(KEY_PREV_BOOT_CONSUMED_SEQ, -1) == seq;
        long prevSavedAt = getPrevBootSavedAt(ctx);
        long now = System.currentTimeMillis();
        if (prevSavedAt > 0 && prevSavedAt <= now
                && now - prevSavedAt > LAST_STATE_FRESH_MS) {
            return null; // 時計が整合していて、かつ12時間を超えている
        }
        String candidate = null;
        if (wasPrevBootPlaying(ctx)) {
            candidate = getPrevBootPkg(ctx);
        } else {
            // スナップショットは「一時停止」: 電源断直前の一時停止なら救済する
            candidate = powerCutCandidate(ctx);
        }
        if (candidate == null || candidate.isEmpty()) return null;
        if (bootRoute) {
            if (consumed) return null; // この起動では既に消費済み
            p.edit().putInt(KEY_PREV_BOOT_CONSUMED_SEQ, seq).commit();
        }
        return candidate;
    }

    /**
     * 「電源断直前の一時停止」を再生扱いにする救済判定 (v0.4.6)。
     *
     * 2026-12-25 の AI BOX 実機で確定した挙動: ユーザーは再生中にエンジンを
     * 切っているのに、前セッションの最終保存状態は「一時停止」だった。
     * ユーザーからの実機情報: この車はエンジンオフ後もしばらくアクセサリー
     * 電源が生きており、AI BOX への通電は続くが、ナビ画面 (車側ディスプレイ)
     * は停止する。そのため、音声の出力先 (HDMI 等) が失われ、
     * ACTION_AUDIO_BECOMING_NOISY でプレーヤーが自動一時停止した可能性が
     * 高い。一時停止の遅延保存 (20秒) が確定したのも、アクセサリー電源で
     * 端末が生き続けたためと符合する。
     *
     * 次のすべてを満たす場合だけ「電源を切る前は実質再生中だった」として、
     * 最後に再生中だったアプリを候補に返す:
     * (a) 前セッションで最後に「再生中」だった記録が、最終状態と同じ
     *     アプリについて残っている。
     * (b') 一次条件: 一時停止の保存時刻の前後 (30秒前〜120秒後) に
     *     AUDIO_BECOMING_NOISY の受信記録がある (= 出力先ロストによる
     *     自動一時停止)。
     * (b'') 二次条件 (NOISY が来ない端末向けの保険): 画面オン最終確認
     *     (last_active_at) が一時停止の保存時刻より
     *     {@link #POWER_CUT_ACTIVE_GAP_MS} 以上先へ進んでいない。
     *     ユーザーが自分で止めて、その後も画面オンで端末を使い続けた
     *     場合は last_active_at が先へ進むので、この条件を満たさない。
     *     (b') (b'') のどちらかを満たせばよい。
     * (c) その一時停止が自アプリのウィジェット操作によるものではない
     *     (self-pause 記録が「最後の再生中」以降・一時停止保存以前にあれば除外)。
     *
     * v0.5.1: (b') (b'') の証拠はスナップショット (prev_boot_noisy_at /
     * prev_boot_active_at) から読む。v0.5.0 まではライブ値 (last_noisy_at /
     * last_active_at) を読んでいたため、起動直後のハートビートが新しい
     * 起動の時刻で上書きした後に判定が走り、(b'') が常に不成立になって
     * 救済が発動しなかった (2026-12-28、Amazon Music の通常終了ケース)。
     */
    private static String powerCutCandidate(Context ctx) {
        String pausedPkg = getPrevBootPkg(ctx);
        long playingAt = getPrevBootPlayingAt(ctx);
        String playingPkg = getPrevBootPlayingPkg(ctx);
        if (playingAt <= 0 || playingPkg == null || playingPkg.isEmpty()) return null;
        if (!playingPkg.equals(pausedPkg)) return null; // (a) 同じアプリ
        long pausedAt = getPrevBootSavedAt(ctx);
        if (pausedAt <= 0) return null;
        long selfAt = getSelfPauseAt(ctx);
        if (selfAt > 0 && selfAt >= playingAt && selfAt <= pausedAt + 5_000) {
            return null; // (c) 自分で止めた一時停止
        }
        // (b') 一次条件: 出力先ロストの記録が一時停止保存の前後にある。
        // v0.5.1: ライブ値ではなくスナップショット (前セッションの値) を読む。
        // ライブ値だと起動直後のハートビートで新しい起動の時刻に変わって
        // しまい、(b'') が常に不成立になっていた (2026-12-28 実機)。
        long noisyAt = getPrevBootNoisyAt(ctx);
        boolean noisyHit = noisyAt > 0
                && noisyAt >= pausedAt - NOISY_BEFORE_SAVE_MS
                && noisyAt <= pausedAt + NOISY_AFTER_SAVE_MS;
        // (b'') 二次条件: 画面オンの確認が一時停止保存より先へ進んでいない
        // (同じくスナップショット値で判定する、v0.5.1)
        long activeAt = getPrevBootActiveAt(ctx);
        boolean activeHit = activeAt > 0
                && activeAt - pausedAt <= POWER_CUT_ACTIVE_GAP_MS;
        if (!noisyHit && !activeHit) return null;
        return playingPkg;
    }

    // ---- 起動時評価の重複防止 (v0.4.5、v0.4.6 で boot_seq 化) ----

    /**
     * 今回の起動の評価が既に済んでいる (重複発火) かどうか。
     * BOOT_COMPLETED と QUICKBOOT_POWERON の両方で発火しても、評価は
     * 1起動につき1回だけにするための判定 (2026-12-25 実機で再開ログが
     * 2件並んだ)。boot_seq が一致し、かつ前回評価から
     * {@link #BOOT_EVAL_DEDUP_MS} 以内なら重複とみなす。時刻条件を付けるのは、
     * 万一再起動の検出を取りこぼして boot_seq が進まなかった場合に、
     * 次の起動の評価まで黙ってしまうのを防ぐため (二重発火は数秒以内に
     * 並ぶので、この範囲で十分に切り分けられる)。
     * 呼び出し前に ensureSnapshotForNewBoot で boot_seq を最新化しておくこと。
     */
    public static boolean isBootEvaluationDuplicate(Context ctx) {
        SharedPreferences p = prefs(ctx);
        if (p.getInt(KEY_BOOT_EVALUATED_SEQ, -1) != p.getInt(KEY_BOOT_SEQ, 0)) {
            return false;
        }
        long at = p.getLong(KEY_BOOT_EVALUATED_AT, 0);
        if (at <= 0) return true;
        return Math.abs(System.currentTimeMillis() - at) <= BOOT_EVAL_DEDUP_MS;
    }

    /** BootReceiver の起動時評価を済ませたことを記録する。 */
    public static void markBootEvaluated(Context ctx) {
        SharedPreferences p = prefs(ctx);
        p.edit().putInt(KEY_BOOT_EVALUATED_SEQ, p.getInt(KEY_BOOT_SEQ, 0))
                .putLong(KEY_BOOT_EVALUATED_AT, System.currentTimeMillis())
                .commit();
    }

    // ---- 自分で一時停止した印 ----

    /** 自アプリの操作で pause を送った時に呼ぶ。 */
    public static void markSelfPause(Context ctx) {
        prefs(ctx).edit().putLong(KEY_SELF_PAUSE_AT, System.currentTimeMillis()).commit();
    }

    /** 直近 windowMs 以内に自分で一時停止していたら true。 */
    public static boolean isSelfPauseRecent(Context ctx, long windowMs) {
        long at = prefs(ctx).getLong(KEY_SELF_PAUSE_AT, 0);
        return at > 0 && System.currentTimeMillis() - at <= windowMs;
    }

    /** 最後に自分で一時停止した時刻 (無ければ 0)。電源断救済の除外判定用。 */
    public static long getSelfPauseAt(Context ctx) {
        return prefs(ctx).getLong(KEY_SELF_PAUSE_AT, 0);
    }

    // ---- 起動時再開の保留フラグ ----

    public static void setPendingResume(Context ctx) {
        prefs(ctx).edit().putLong(KEY_PENDING_RESUME_AT, System.currentTimeMillis()).commit();
    }

    /**
     * 保留フラグが新しければ消費 (クリア) して true を返す。
     * リスナーサービス接続時に、BootReceiver の実行が間に合わなかった場合の保険として使う。
     */
    public static boolean consumePendingResume(Context ctx) {
        SharedPreferences p = prefs(ctx);
        long at = p.getLong(KEY_PENDING_RESUME_AT, 0);
        if (at <= 0) return false;
        p.edit().remove(KEY_PENDING_RESUME_AT).commit();
        return System.currentTimeMillis() - at <= PENDING_RESUME_FRESH_MS;
    }

    // ---- アプリを開いた時の再開マーカー (v0.3.3) ----

    /**
     * 「アプリを開いた時に自動再開を試みる」ための保留マーカー。
     * BootReceiver が保留フラグと一緒に立て、MainActivity が表示時に消費する。
     * リスナー接続時の保留フラグ ({@link #consumePendingResume}) とは別に管理する:
     * そちらは接続時に消費されてしまうため、裏側の試行がすべて失敗した後に
     * ユーザーがアプリを開いた時には残っていない。こちらはアプリを開く
     * (または通知タップで再開する) まで残り続けるのが役割。
     */
    public static void setOpenResumePending(Context ctx) {
        prefs(ctx).edit().putLong(KEY_OPEN_RESUME_AT, System.currentTimeMillis()).commit();
    }

    /**
     * マーカーが立っていて、かつ古すぎないか。
     * 鮮度の本判定は保存状態側 ({@link #hasFreshPlayingState}、12時間) で行い、
     * こちらも同じ12時間を上限にして、はるか昔のマーカーを拾わないようにする。
     */
    public static boolean hasOpenResumePending(Context ctx) {
        long at = prefs(ctx).getLong(KEY_OPEN_RESUME_AT, 0);
        return at > 0 && System.currentTimeMillis() - at <= LAST_STATE_FRESH_MS;
    }

    public static void clearOpenResumePending(Context ctx) {
        prefs(ctx).edit().remove(KEY_OPEN_RESUME_AT).commit();
    }
}
