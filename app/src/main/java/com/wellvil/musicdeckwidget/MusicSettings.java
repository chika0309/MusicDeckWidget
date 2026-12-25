package com.wellvil.musicdeckwidget;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;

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
    private static final String KEY_SELF_PAUSE_AT = "self_pause_at";
    private static final String KEY_PENDING_RESUME_AT = "pending_resume_at";
    private static final String KEY_OPEN_RESUME_AT = "open_resume_at";

    /** 起動時再開を認める保存状態の鮮度 (12時間)。 */
    public static final long LAST_STATE_FRESH_MS = 12L * 60 * 60 * 1000;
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

    // ---- 最後の再生状態 ----

    /**
     * 再生状態が変わるたびに MediaHub から呼ばれる。
     * v0.4.3: apply() (非同期) から commit() (同期) に変更した。
     * 車載機は電源が突然落ちるため、apply() の書き込みがストレージへ
     * 届く前に電源が切れると「再生中だった」記録ごと消えてしまう
     * (2026-12-25 の AI BOX 実機: 再生を確認したのに起動時ログが
     * 「記録なし」だった)。状態変化のたびの小さな書き込みなので同期でも問題ない。
     */
    public static void saveLastState(Context ctx, boolean playing, String pkg) {
        SharedPreferences.Editor e = prefs(ctx).edit()
                .putBoolean(KEY_LAST_PLAYING, playing)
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

    /**
     * 起動時再開の候補アプリを返す (再開すべきでなければ null、v0.3.6)。
     * 通常は保存状態が「再生中」で鮮度内なら、そのアプリが候補。
     * それに加えて「起動直後の上書き」の救済を行う: AI BOX のように、
     * 起動直後に音楽アプリが一時停止状態のセッションを復元し、
     * リスナーの状態記録が「一時停止」で保存状態を上書きしてしまうと、
     * 電源を切る前は再生中だったのに再開が見送られてしまう (2026-12-24 実機)。
     * そこで、最後に「再生中」と記録したのが今回の起動より前で鮮度内、
     * かつ現在の保存状態 (一時停止) が今回の起動より後に書かれたものなら、
     * その一時停止は起動直後の復元セッションによる上書きとみなし、
     * 「再生中だった」アプリを候補として返す。
     */
    public static String resumeCandidatePkg(Context ctx) {
        if (hasFreshPlayingState(ctx)) {
            String pkg = getLastPkg(ctx);
            return pkg == null || pkg.isEmpty() ? null : pkg;
        }
        long playingAt = getLastPlayingAt(ctx);
        String playingPkg = getLastPlayingPkg(ctx);
        if (playingAt <= 0 || playingPkg == null || playingPkg.isEmpty()) return null;
        long now = System.currentTimeMillis();
        if (now - playingAt > LAST_STATE_FRESH_MS) return null;
        long bootAt = now - SystemClock.elapsedRealtime();
        // 「再生中」の記録が今回の起動より前で、
        // 現在の保存状態が今回の起動より後に書かれている場合だけ救済する。
        // (起動前に自分で止めて終わっていた場合は saved_at も起動前なので対象外)
        if (playingAt >= bootAt) return null;
        if (getLastSavedAt(ctx) <= bootAt) return null;
        return playingPkg;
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
