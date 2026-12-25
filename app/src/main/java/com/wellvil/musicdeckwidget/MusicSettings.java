package com.wellvil.musicdeckwidget;

import android.content.Context;
import android.content.SharedPreferences;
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
 *   起動回数カウンタ (Settings.Global.BOOT_COUNT) を使い、壁時計に依存せずに
 *   「電源を切る前は再生中だったか」を判定する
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
    // v0.4.5: BOOT_COUNT ベースの再開判定用キー群
    private static final String KEY_LAST_BOOT_COUNT = "last_boot_count";
    private static final String KEY_PREV_BOOT_PLAYING = "prev_boot_playing";
    private static final String KEY_PREV_BOOT_PKG = "prev_boot_pkg";
    private static final String KEY_PREV_BOOT_SAVED_AT = "prev_boot_saved_at";
    private static final String KEY_PREV_BOOT_PLAYING_AT = "prev_boot_playing_at";
    private static final String KEY_PREV_BOOT_PLAYING_PKG = "prev_boot_playing_pkg";
    private static final String KEY_PREV_BOOT_SNAPSHOT_COUNT = "prev_boot_snapshot_count";
    private static final String KEY_PREV_BOOT_CONSUMED_COUNT = "prev_boot_consumed_count";
    private static final String KEY_BOOT_EVALUATED_COUNT = "boot_evaluated_count";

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

    // ---- 起動回数カウンタ (v0.4.5) ----

    /**
     * 端末の起動回数カウンタ (Settings.Global.BOOT_COUNT) を返す。
     * 起動のたびに増える単調カウンタで、壁時計がずれていても影響を受けない。
     * 取得できない環境 (値が負など) では -1 を返す。その場合の再開判定は
     * 従来の壁時計ロジックにフォールバックする ({@link #resumeCandidateInternal} 参照)。
     */
    public static int currentBootCount(Context ctx) {
        try {
            int v = Settings.Global.getInt(
                    ctx.getApplicationContext().getContentResolver(),
                    Settings.Global.BOOT_COUNT, -1);
            return v < 0 ? -1 : v;
        } catch (RuntimeException e) {
            return -1;
        }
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
     * v0.4.5: 保存の冒頭で BOOT_COUNT を確認し、この起動で初めての保存なら、
     * 上書きする前に現在の保存状態 (= 前セッションの最終状態) を prev_boot_*
     * キー群へスナップショットする。あわせて現在の BOOT_COUNT を
     * last_boot_count に記録する。BOOT_COUNT が取得できない場合は
     * スナップショットも行わず、従来どおりの保存だけを行う。
     */
    public static void saveLastState(Context ctx, boolean playing, String pkg) {
        SharedPreferences p = prefs(ctx);
        SharedPreferences.Editor e = p.edit();
        int bootCount = currentBootCount(ctx);
        if (bootCount >= 0 && p.getInt(KEY_LAST_BOOT_COUNT, -1) != bootCount) {
            // この起動で初めての保存: 前セッションの最終状態を退避してから上書きする。
            // 起動直後に復元された一時停止セッションが保存状態を上書きしても、
            // 「電源を切る前は再生中だったか」が prev_boot_* に残る。
            long prevSavedAt = p.getLong(KEY_LAST_SAVED_AT, 0);
            if (prevSavedAt > 0) {
                e.putBoolean(KEY_PREV_BOOT_PLAYING, p.getBoolean(KEY_LAST_PLAYING, false))
                        .putString(KEY_PREV_BOOT_PKG, p.getString(KEY_LAST_PKG, ""))
                        .putLong(KEY_PREV_BOOT_SAVED_AT, prevSavedAt)
                        .putLong(KEY_PREV_BOOT_PLAYING_AT, p.getLong(KEY_LAST_PLAYING_AT, 0))
                        .putString(KEY_PREV_BOOT_PLAYING_PKG,
                                p.getString(KEY_LAST_PLAYING_PKG, ""));
            } else {
                // 前セッションの記録自体が無い (初回起動など) なら、
                // 古いスナップショットが残らないよう消しておく
                e.remove(KEY_PREV_BOOT_PLAYING)
                        .remove(KEY_PREV_BOOT_PKG)
                        .remove(KEY_PREV_BOOT_SAVED_AT)
                        .remove(KEY_PREV_BOOT_PLAYING_AT)
                        .remove(KEY_PREV_BOOT_PLAYING_PKG);
            }
            // スナップショットを取った起動の番号も記録する。
            // 再開判定では「今回の起動で取られたスナップショット」だけを信用する
            // (前回起動で取られたままの古いスナップショットを誤って使わないため)。
            e.putInt(KEY_PREV_BOOT_SNAPSHOT_COUNT, bootCount);
            e.putInt(KEY_LAST_BOOT_COUNT, bootCount);
        }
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

    // ---- 前セッションのスナップショット (v0.4.5) ----

    /** 今回の起動で取られたスナップショットが存在するか。 */
    public static boolean hasPrevBootState(Context ctx) {
        SharedPreferences p = prefs(ctx);
        if (p.getLong(KEY_PREV_BOOT_SAVED_AT, 0) <= 0) return false;
        int bootCount = currentBootCount(ctx);
        // BOOT_COUNT が読める環境では、今回の起動で取られたものだけを有効とする
        return bootCount < 0
                || p.getInt(KEY_PREV_BOOT_SNAPSHOT_COUNT, -1) == bootCount;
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
     * 候補判定の本体 (v0.4.5 で BOOT_COUNT ベースに作り替え)。
     *
     * 1. 現在の保存状態が「再生中」で鮮度内なら、そのアプリが候補 (従来どおり)。
     * 2. BOOT_COUNT が取得できる場合は、前セッションのスナップショットで判定する。
     *    起動直後に復元セッションが一時停止で保存状態を上書きしても (2026-12-24 実機)、
     *    スナップショットには「電源を切る前の最終状態」が残っている。
     *    - スナップショットが「再生中」ならそのアプリが候補。
     *      ユーザーが自分で一時停止してから電源を切った場合はスナップショットも
     *      「一時停止」になるので候補にしない (従来の正しい挙動)。
     *    - 鮮度 (12時間) チェックは、スナップショットの saved_at が現在時刻以下の
     *      時だけ行う。saved_at が現在時刻より未来 = 起動直後の時計が巻き戻って
     *      いた (2026-12-25 の AI BOX 実機では起動直後に 6月4日と表示された) 場合は
     *      経過時間が測れないので、年齢不明として候補を認める。
     *    - bootRoute の時は、候補を返したらこの起動での消費済みを記録する。
     * 3. BOOT_COUNT が取得できない場合のみ、従来 (v0.3.6) の壁時計ロジックで
     *    救済判定を行う (フォールバック)。
     */
    private static String resumeCandidateInternal(Context ctx, boolean bootRoute) {
        if (hasFreshPlayingState(ctx)) {
            String pkg = getLastPkg(ctx);
            return pkg == null || pkg.isEmpty() ? null : pkg;
        }
        int bootCount = currentBootCount(ctx);
        if (bootCount >= 0) {
            SharedPreferences p = prefs(ctx);
            // 今回の起動で取られたスナップショットだけを信用する。
            // まだこの起動で保存が起きていない (BootReceiver が最初の保存より
            // 先に評価した) 場合はスナップショットが前セッションのものではないので
            // 使わない。その場合は現在の保存状態 (= 前セッションの最終状態そのもの) が
            // 上の 1. で判定済みなので、ここで null を返して正しい。
            if (!hasPrevBootState(ctx)) return null;
            if (!wasPrevBootPlaying(ctx)) return null;
            String prevPkg = getPrevBootPkg(ctx);
            if (prevPkg == null || prevPkg.isEmpty()) return null;
            if (bootRoute
                    && p.getInt(KEY_PREV_BOOT_CONSUMED_COUNT, -1) == bootCount) {
                return null; // この起動では既に消費済み
            }
            long prevSavedAt = getPrevBootSavedAt(ctx);
            long now = System.currentTimeMillis();
            if (prevSavedAt > 0 && prevSavedAt <= now
                    && now - prevSavedAt > LAST_STATE_FRESH_MS) {
                return null; // 時計が整合していて、かつ12時間を超えている
            }
            if (bootRoute) {
                p.edit().putInt(KEY_PREV_BOOT_CONSUMED_COUNT, bootCount).commit();
            }
            return prevPkg;
        }
        // フォールバック: BOOT_COUNT が取得できない環境では従来の壁時計ロジック。
        // 「最後に再生中と記録したのが今回の起動より前で鮮度内、かつ現在の保存状態が
        // 今回の起動より後に書かれている」場合だけ、起動直後の上書きとみなして救済する。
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

    // ---- 起動時評価の重複防止 (v0.4.5) ----

    /**
     * BootReceiver の起動時評価を済ませた BOOT_COUNT を返す (未評価なら -1)。
     * BOOT_COMPLETED と QUICKBOOT_POWERON の両方で発火しても、評価は
     * 1起動につき1回だけにするための記録 (2026-12-25 実機で再開ログが
     * 2件並んだ)。BOOT_COUNT が取得できない環境では常に -1 扱いで、
     * 重複防止は効かない (従来動作のまま)。
     */
    public static int getBootEvaluatedCount(Context ctx) {
        return prefs(ctx).getInt(KEY_BOOT_EVALUATED_COUNT, -1);
    }

    /** BootReceiver の起動時評価を済ませたことを記録する。 */
    public static void markBootEvaluated(Context ctx, int bootCount) {
        prefs(ctx).edit().putInt(KEY_BOOT_EVALUATED_COUNT, bootCount).commit();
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
