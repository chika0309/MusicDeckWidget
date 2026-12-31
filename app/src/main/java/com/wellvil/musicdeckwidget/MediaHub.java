package com.wellvil.musicdeckwidget;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.List;

/**
 * 他アプリのメディアセッションへの接続を一元管理する。
 * MediaListenerService の接続を契機にセッション一覧を監視し、
 * 「対象セッション」の中から優先順位に従って1つを選んで保持する。
 * 変化があれば UI リスナーとウィジェットへ即時通知する。
 *
 * 対象セッション (v0.2.2): 既知の音楽アプリと既定アプリのみ。
 * ニュース読み上げ・動画系など対象外のセッションは一切掴まない
 * (設定「その他のアプリも対象にする」が ON の時だけ全セッション対象)。
 * 優先順位: (a) 再生中 (既定アプリ → 直近の対象 → 最新)
 *           (b) 既定アプリのセッション (一時停止中でも)
 *           (c) 一時停止中の対象セッション (直近のもの)
 *
 * 空セッション (v0.3.1): メタデータが実質空 (曲名・表示タイトル・
 * アーティスト・表示サブタイトルがすべて空で duration も 0 以下) の
 * セッションは、起動直後のアプリが作る「器だけ」のセッションとみなし、
 * 上記のどの段でも選ばない。表示・操作・歌詞取得・状態保存・自動再開の
 * 対象にもならない。後からメタデータが入った場合は、空セッション監視
 * (updateEmptyWatchers) が検知して選び直す。
 */
public final class MediaHub {

    /** UI (MainActivity) への変化通知。 */
    public interface UiListener {
        void onMediaChanged();
    }

    /** 表示用スナップショット。 */
    public static final class Snapshot {
        public boolean hasSession;
        public String title = "";
        public String artist = "";
        public String album = "";
        public String sourcePkg = "";
        public String sourceLabel = "";
        public Bitmap art;
        public int state = PlaybackState.STATE_NONE;
        public long positionMs = 0;
        public long durationMs = 0;

        public boolean isPlaying() {
            return state == PlaybackState.STATE_PLAYING
                    || state == PlaybackState.STATE_BUFFERING;
        }
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final List<UiListener> UI_LISTENERS = new ArrayList<>();

    private static Context appCtx;
    private static MediaController controller;
    private static boolean sessionsListenerRegistered = false;

    private static final MediaController.Callback CONTROLLER_CALLBACK = new MediaController.Callback() {
        @Override
        public void onMetadataChanged(MediaMetadata metadata) {
            notifyChanged();
        }

        @Override
        public void onPlaybackStateChanged(PlaybackState state) {
            notifyChanged();
        }

        @Override
        public void onSessionDestroyed() {
            refreshSessions(appCtx);
        }
    };

    private static final MediaSessionManager.OnActiveSessionsChangedListener SESSIONS_LISTENER =
            controllers -> pickAndRegister(controllers);

    private MediaHub() {
    }

    // ---- ライフサイクル ----

    /** リスナーサービス接続時・画面表示時に呼ぶ。 */
    public static synchronized void attach(Context ctx) {
        if (ctx == null) return;
        appCtx = ctx.getApplicationContext();
        registerSessionsListener();
        refreshSessions(appCtx);
    }

    /** リスナーサービス切断時。 */
    public static synchronized void detach(Context ctx) {
        unregisterSessionsListener();
        clearEmptyWatchers();
        setController(null);
        notifyChanged();
    }

    private static void registerSessionsListener() {
        if (sessionsListenerRegistered || appCtx == null) return;
        try {
            MediaSessionManager msm = manager(appCtx);
            if (msm == null) return;
            msm.addOnActiveSessionsChangedListener(SESSIONS_LISTENER, listenerComponent(appCtx), MAIN);
            sessionsListenerRegistered = true;
        } catch (RuntimeException e) {
            // 通知アクセス未許可の間は監視できない (許可後に attach が呼ばれる)
            sessionsListenerRegistered = false;
        }
    }

    private static void unregisterSessionsListener() {
        if (!sessionsListenerRegistered || appCtx == null) return;
        try {
            MediaSessionManager msm = manager(appCtx);
            if (msm != null) msm.removeOnActiveSessionsChangedListener(SESSIONS_LISTENER);
        } catch (RuntimeException ignored) {
        }
        sessionsListenerRegistered = false;
    }

    /** 現在のセッション一覧を取り直して選び直す。 */
    public static synchronized void refreshSessions(Context ctx) {
        if (ctx == null) return;
        appCtx = ctx.getApplicationContext();
        List<MediaController> list = null;
        try {
            MediaSessionManager msm = manager(appCtx);
            if (msm != null) list = msm.getActiveSessions(listenerComponent(appCtx));
        } catch (RuntimeException e) {
            list = null; // 通知アクセス未許可
        }
        pickAndRegister(list);
    }

    /** 直近まで対象として選んでいたセッションのパッケージ (優先順位 (a) の判定用)。 */
    private static String lastTargetPkg = "";

    private static boolean isTarget(MediaController c) {
        if (c == null) return false;
        if (appCtx == null) return true; // 文脈が無い間は絞らない (通常は attach 済み)
        return MusicSettings.isTargetPkg(appCtx, c.getPackageName());
    }

    private static boolean isPlaying(MediaController c) {
        PlaybackState st = c.getPlaybackState();
        return st != null && st.getState() == PlaybackState.STATE_PLAYING;
    }

    /**
     * 「空セッション」判定 (v0.3.1)。
     * 曲名 (TITLE / DISPLAY_TITLE) とアーティスト (ARTIST / ALBUM_ARTIST /
     * DISPLAY_SUBTITLE) がすべて空で、duration も 0 以下のものを空とみなす。
     * 起動直後の Amazon Music のように、器だけ先に作られるセッションが対象。
     * 判定できない (例外) 場合は、誤って本物を除外しないよう「空でない」側に倒す。
     */
    private static boolean isEmptySession(MediaController c) {
        if (c == null) return true;
        try {
            MediaMetadata md = c.getMetadata();
            if (md == null) return true;
            String title = firstText(md,
                    MediaMetadata.METADATA_KEY_TITLE,
                    MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
            String artist = firstText(md,
                    MediaMetadata.METADATA_KEY_ARTIST,
                    MediaMetadata.METADATA_KEY_ALBUM_ARTIST,
                    MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE);
            long duration = md.containsKey(MediaMetadata.METADATA_KEY_DURATION)
                    ? md.getLong(MediaMetadata.METADATA_KEY_DURATION) : 0;
            return title.isEmpty() && artist.isEmpty() && duration <= 0;
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ---- 空セッションの監視 ----
    // 空セッションは選択対象から外れるため、通常のコールバックでは
    // 「後からメタデータが入った」変化を拾えない。そこで空の間だけ
    // 専用コールバックを登録し、メタデータ到着を検知して選び直す。

    private static final java.util.Map<android.media.session.MediaSession.Token, MediaController> EMPTY_WATCH_CONTROLLERS =
            new java.util.HashMap<>();
    private static final java.util.Map<android.media.session.MediaSession.Token, MediaController.Callback> EMPTY_WATCH_CALLBACKS =
            new java.util.HashMap<>();

    private static MediaController.Callback newEmptyWatchCallback() {
        return new MediaController.Callback() {
            @Override
            public void onMetadataChanged(MediaMetadata metadata) {
                // 空セッションにメタデータが入った可能性があるので選び直す
                MAIN.post(() -> refreshSessions(appCtx));
            }

            @Override
            public void onSessionDestroyed() {
                MAIN.post(() -> refreshSessions(appCtx));
            }
        };
    }

    /** 現在のセッション一覧に合わせて空セッション監視を付け外しする。 */
    private static synchronized void updateEmptyWatchers(List<MediaController> list) {
        // 今回の一覧にある「対象パッケージ かつ 空」のセッション (トークン → コントローラー)
        java.util.Map<android.media.session.MediaSession.Token, MediaController> current =
                new java.util.HashMap<>();
        if (list != null) {
            for (MediaController c : list) {
                if (isTarget(c) && isEmptySession(c)) {
                    current.put(c.getSessionToken(), c);
                }
            }
        }
        // 一覧から消えた / 空でなくなったセッションの監視を外す
        for (android.media.session.MediaSession.Token token
                : new ArrayList<>(EMPTY_WATCH_CALLBACKS.keySet())) {
            if (!current.containsKey(token)) {
                MediaController c = EMPTY_WATCH_CONTROLLERS.remove(token);
                MediaController.Callback cb = EMPTY_WATCH_CALLBACKS.remove(token);
                if (c != null && cb != null) {
                    try {
                        c.unregisterCallback(cb);
                    } catch (RuntimeException ignored) {
                    }
                }
            }
        }
        // 新しく現れた空セッションに監視を付ける
        for (java.util.Map.Entry<android.media.session.MediaSession.Token, MediaController> e
                : current.entrySet()) {
            if (EMPTY_WATCH_CALLBACKS.containsKey(e.getKey())) continue;
            MediaController.Callback cb = newEmptyWatchCallback();
            try {
                e.getValue().registerCallback(cb, MAIN);
                EMPTY_WATCH_CONTROLLERS.put(e.getKey(), e.getValue());
                EMPTY_WATCH_CALLBACKS.put(e.getKey(), cb);
            } catch (RuntimeException ignored) {
            }
        }
    }

    /** 監視をすべて外す (リスナー切断時)。 */
    private static synchronized void clearEmptyWatchers() {
        for (android.media.session.MediaSession.Token token
                : new ArrayList<>(EMPTY_WATCH_CALLBACKS.keySet())) {
            MediaController c = EMPTY_WATCH_CONTROLLERS.remove(token);
            MediaController.Callback cb = EMPTY_WATCH_CALLBACKS.remove(token);
            if (c != null && cb != null) {
                try {
                    c.unregisterCallback(cb);
                } catch (RuntimeException ignored) {
                }
            }
        }
    }

    private static synchronized void pickAndRegister(List<MediaController> list) {
        // 空セッションの監視を最新の一覧に合わせる (後からメタデータが入った場合に選び直すため)
        updateEmptyWatchers(list);
        // 対象セッションのうち、空でないものだけに絞る
        // (対象外だけ / 空だけの場合は「セッションなし」扱い)
        List<MediaController> targets = new ArrayList<>();
        if (list != null) {
            for (MediaController c : list) {
                if (isTarget(c) && !isEmptySession(c)) targets.add(c);
            }
        }
        String defPkg = appCtx != null ? MusicSettings.getDefaultPkg(appCtx) : "";
        MediaController chosen = null;
        // (a) 再生中のセッション: 既定アプリ → 直近まで対象だったもの → 一覧の先頭 (最新)
        for (MediaController c : targets) {
            if (isPlaying(c) && c.getPackageName().equals(defPkg)) { chosen = c; break; }
        }
        if (chosen == null) {
            for (MediaController c : targets) {
                if (isPlaying(c) && c.getPackageName().equals(lastTargetPkg)) { chosen = c; break; }
            }
        }
        if (chosen == null) {
            for (MediaController c : targets) {
                if (isPlaying(c)) { chosen = c; break; }
            }
        }
        // (b) 既定アプリのセッション (一時停止中でも)
        if (chosen == null && !defPkg.isEmpty()) {
            for (MediaController c : targets) {
                if (c.getPackageName().equals(defPkg)) { chosen = c; break; }
            }
        }
        // (c) 一時停止中の対象セッション (一覧の先頭 = 直近のもの)
        if (chosen == null && !targets.isEmpty()) chosen = targets.get(0);
        if (chosen != null) lastTargetPkg = chosen.getPackageName();
        setController(chosen);
        notifyChanged();
    }

    private static synchronized void setController(MediaController next) {
        if (controller == next) return;
        if (controller != null) {
            try {
                controller.unregisterCallback(CONTROLLER_CALLBACK);
            } catch (RuntimeException ignored) {
            }
        }
        controller = next;
        if (controller != null) {
            try {
                controller.registerCallback(CONTROLLER_CALLBACK, MAIN);
            } catch (RuntimeException ignored) {
            }
        }
    }

    // ---- スナップショット ----

    public static synchronized Snapshot snapshot(Context ctx) {
        Snapshot s = new Snapshot();
        MediaController c = controller;
        if (c == null) return s;
        try {
            s.hasSession = true;
            s.sourcePkg = c.getPackageName();
            s.sourceLabel = appLabel(ctx, s.sourcePkg);
            MediaMetadata md = c.getMetadata();
            if (md != null) {
                s.title = firstText(md,
                        MediaMetadata.METADATA_KEY_TITLE,
                        MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
                s.artist = firstText(md,
                        MediaMetadata.METADATA_KEY_ARTIST,
                        MediaMetadata.METADATA_KEY_ALBUM_ARTIST,
                        MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE);
                s.album = firstText(md, MediaMetadata.METADATA_KEY_ALBUM);
                Bitmap art = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
                if (art == null) art = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
                if (art == null) art = md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
                s.art = art;
                if (md.containsKey(MediaMetadata.METADATA_KEY_DURATION)) {
                    s.durationMs = Math.max(0, md.getLong(MediaMetadata.METADATA_KEY_DURATION));
                }
            }
            PlaybackState st = c.getPlaybackState();
            if (st != null) {
                s.state = st.getState();
                long pos = st.getPosition();
                if (st.getState() == PlaybackState.STATE_PLAYING) {
                    long elapsed = SystemClock.elapsedRealtime() - st.getLastPositionUpdateTime();
                    if (elapsed > 0) pos += (long) (elapsed * st.getPlaybackSpeed());
                }
                if (pos < 0) pos = 0;
                if (s.durationMs > 0 && pos > s.durationMs) pos = s.durationMs;
                s.positionMs = pos;
            }
        } catch (RuntimeException e) {
            // セッションが途中で消えた場合などは「無し」扱いに倒す
            return new Snapshot();
        }
        return s;
    }

    private static String firstText(MediaMetadata md, String... keys) {
        for (String k : keys) {
            String v = md.getString(k);
            if (v != null && !v.trim().isEmpty()) return v;
        }
        return "";
    }

    private static String appLabel(Context ctx, String pkg) {
        if (ctx == null || pkg == null || pkg.isEmpty()) return pkg == null ? "" : pkg;
        try {
            PackageManager pm = ctx.getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence label = pm.getApplicationLabel(ai);
            if (label != null && label.length() > 0) return label.toString();
        } catch (Exception ignored) {
        }
        // Android 11 以降は <queries> 宣言の無いパッケージの情報が引けないため、
        // 代表的な音楽アプリだけは既知の表示名にフォールバックする (v0.2.1)。
        String known = KNOWN_APP_LABELS.get(pkg);
        return known != null ? known : pkg;
    }

    /** パッケージ可視性の制限で名前が引けない場合の、既知の音楽アプリ表示名。 */
    private static final java.util.Map<String, String> KNOWN_APP_LABELS = new java.util.HashMap<>();
    static {
        KNOWN_APP_LABELS.put("com.spotify.music", "Spotify");
        KNOWN_APP_LABELS.put("com.amazon.mp3", "Amazon Music");
        KNOWN_APP_LABELS.put("com.google.android.apps.youtube.music", "YouTube Music");
        KNOWN_APP_LABELS.put("com.apple.android.music", "Apple Music");
        KNOWN_APP_LABELS.put("com.maxmpz.audioplayer", "Poweramp");
        KNOWN_APP_LABELS.put("jp.co.cyberagent.awa", "AWA");
        KNOWN_APP_LABELS.put("jp.linecorp.linmusic", "LINE MUSIC");
        KNOWN_APP_LABELS.put("jp.co.rakuten.music", "楽天ミュージック");
        KNOWN_APP_LABELS.put("deezer.android.app", "Deezer");
        KNOWN_APP_LABELS.put("com.aspiro.tidal", "TIDAL");
        KNOWN_APP_LABELS.put("com.soundcloud.android", "SoundCloud");
        KNOWN_APP_LABELS.put("jp.radiko.Player", "radiko");
    }

    // ---- 操作 ----

    public static synchronized void playPause() {
        MediaController c = controller;
        if (c == null) {
            // セッションが無い時は、既定アプリが指定されていれば
            // 「起動 → セッションを待つ → 再生」のシーケンスに回す
            Context ctx = appCtx;
            if (ctx != null) {
                String def = MusicSettings.getDefaultPkg(ctx);
                if (!def.isEmpty()) {
                    // v0.5.4: このシーケンスにも再開ログの記録を付ける。
                    // v0.5.3 までは無記録で、同時実行ガードを保持して
                    // いるのがこの処理でも、ログからは追えなかった。
                    LaunchPlayHelper.startSequence(ctx, def, false, null,
                            LaunchPlayHelper.POLL_TIMEOUT_MS,
                            ResumeLog.beginAttempt(ctx, ResumeLog.ROUTE_PLAY_BUTTON));
                }
            }
            return;
        }
        try {
            PlaybackState st = c.getPlaybackState();
            boolean playing = st != null && st.getState() == PlaybackState.STATE_PLAYING;
            if (playing) {
                // 自分で止めた印を付ける (見張り役が誤って再開しないように)
                if (appCtx != null) MusicSettings.markSelfPause(appCtx);
                c.getTransportControls().pause();
            } else {
                c.getTransportControls().play();
            }
        } catch (RuntimeException ignored) {
        }
        delayedRefresh();
    }

    /** 指定パッケージのセッション (MediaController) を探す。無ければ null。 */
    public static synchronized MediaController controllerForPackage(Context ctx, String pkg) {
        if (ctx == null || pkg == null || pkg.isEmpty()) return null;
        try {
            MediaSessionManager msm = manager(ctx);
            if (msm == null) return null;
            List<MediaController> list = msm.getActiveSessions(listenerComponent(ctx));
            if (list == null) return null;
            for (MediaController c : list) {
                if (pkg.equals(c.getPackageName())) return c;
            }
        } catch (RuntimeException ignored) {
            // 通知アクセス未許可など
        }
        return null;
    }

    /** 指定コントローラーへ再生を送る。 */
    public static void playController(MediaController c) {
        if (c == null) return;
        try {
            c.getTransportControls().play();
        } catch (RuntimeException ignored) {
        }
        delayedRefresh();
    }

    /** いずれかのセッションが再生中か。 */
    public static synchronized boolean anySessionPlaying(Context ctx) {
        return anyOtherSessionPlaying(ctx, null);
    }

    /**
     * 「対象セッション」の中で再生中のものがあるか (v0.2.2)。
     * 対象外セッション (ニュース読み上げ等) が再生中でも true にならない。
     * 起動→再生シーケンスや見張り役の判定はこちらを使う。
     */
    public static synchronized boolean anyTargetSessionPlaying(Context ctx, String exceptPkg) {
        if (ctx == null) return false;
        try {
            MediaSessionManager msm = manager(ctx);
            if (msm == null) return false;
            List<MediaController> list = msm.getActiveSessions(listenerComponent(ctx));
            if (list == null) return false;
            for (MediaController c : list) {
                if (exceptPkg != null && exceptPkg.equals(c.getPackageName())) continue;
                if (!MusicSettings.isTargetPkg(ctx, c.getPackageName())) continue;
                PlaybackState st = c.getPlaybackState();
                if (st != null && st.getState() == PlaybackState.STATE_PLAYING) return true;
            }
        } catch (RuntimeException ignored) {
        }
        return false;
    }

    /** exceptPkg 以外のセッションで再生中のものがあるか。 */
    public static synchronized boolean anyOtherSessionPlaying(Context ctx, String exceptPkg) {
        if (ctx == null) return false;
        try {
            MediaSessionManager msm = manager(ctx);
            if (msm == null) return false;
            List<MediaController> list = msm.getActiveSessions(listenerComponent(ctx));
            if (list == null) return false;
            for (MediaController c : list) {
                if (exceptPkg != null && exceptPkg.equals(c.getPackageName())) continue;
                PlaybackState st = c.getPlaybackState();
                if (st != null && st.getState() == PlaybackState.STATE_PLAYING) return true;
            }
        } catch (RuntimeException ignored) {
        }
        return false;
    }

    /** アプリの表示名を返す (ウィジェットの案内文用)。 */
    public static String labelFor(Context ctx, String pkg) {
        return appLabel(ctx, pkg);
    }

    public static synchronized void next() {
        MediaController c = controller;
        if (c == null) return;
        try {
            c.getTransportControls().skipToNext();
        } catch (RuntimeException ignored) {
        }
        delayedRefresh();
    }

    public static synchronized void prev() {
        MediaController c = controller;
        if (c == null) return;
        try {
            c.getTransportControls().skipToPrevious();
        } catch (RuntimeException ignored) {
        }
        delayedRefresh();
    }

    public static synchronized void seekTo(long posMs) {
        MediaController c = controller;
        if (c == null) return;
        try {
            c.getTransportControls().seekTo(Math.max(0, posMs));
        } catch (RuntimeException ignored) {
        }
        delayedRefresh();
    }

    private static void delayedRefresh() {
        // 操作直後は状態変化コールバックが来るが、来ないアプリもあるので保険で再描画
        MAIN.postDelayed(() -> {
            notifyChanged();
        }, 350);
    }

    // ---- 通知まわり ----

    public static void addUiListener(UiListener l) {
        synchronized (UI_LISTENERS) {
            if (!UI_LISTENERS.contains(l)) UI_LISTENERS.add(l);
        }
    }

    public static void removeUiListener(UiListener l) {
        synchronized (UI_LISTENERS) {
            UI_LISTENERS.remove(l);
        }
    }

    // ---- 状態の保存と見張り役 ----

    private static int lastKnownState = PlaybackState.STATE_NONE;
    private static String lastKnownPkg = "";
    private static int watchdogEpisode = 0;
    private static boolean watchdogSent = false;

    /**
     * 変化通知のたびに呼ばれる状態トラッキング。
     * - 「最後の再生状態」を保存する (起動時再開用)。一時停止の保存は
     *   v0.3.6 から 20 秒の猶予付き (schedulePausedSave)。保存の上書きルール (v0.3.4):
     *   - 再生中のセッションは常に保存する。
     *   - 一時停止中のセッションは、(a) 保存先パッケージと一致する場合と、
     *     (b) 同じセッションの「再生中 → 停止」の遷移を実際に観測した場合だけ保存する。
     *     再起動後に別アプリが勝手に出す幽霊セッション (再生を一度も観測していない
     *     一時停止セッション) では上書きしない。
     *   - セッションが無い時は上書きしない (電源断でアプリごと消えた場合に
     *     「再生中だった」記録を残すため)。
     * - 「再生中 → 一時停止」の変化を検出して見張り役を起動する。
     */
    private static synchronized void trackState() {
        if (appCtx == null) return;
        Snapshot s = snapshot(appCtx);
        boolean wasPlaying = lastKnownState == PlaybackState.STATE_PLAYING
                || lastKnownState == PlaybackState.STATE_BUFFERING;
        // 同じセッションで「再生中 → 停止」の遷移を実際に観測したか (v0.3.4)。
        // lastKnownState / lastKnownPkg は前回観測時の値で、この時点ではまだ更新されていない。
        boolean observedStopTransition = wasPlaying && s.hasSession && !s.isPlaying()
                && !lastKnownPkg.isEmpty() && lastKnownPkg.equals(s.sourcePkg);
        if (s.hasSession && MusicSettings.isTargetPkg(appCtx, s.sourcePkg)) {
            // 起動時再開の保存も対象セッションのみ (対象外アプリの状態は保存しない)
            if (s.isPlaying()) {
                cancelPendingPausedSave();
                MusicSettings.saveLastState(appCtx, true, s.sourcePkg);
                // v0.5.0: 電源断後の「検索から再生」のクエリ用に、
                // 再生中の曲名もあわせて残す (タイトルが取れた時だけ)。
                MusicSettings.saveLastTrack(appCtx, s.sourcePkg, s.title, s.artist);
            } else if (s.sourcePkg.equals(MusicSettings.getLastPkg(appCtx))
                    || observedStopTransition) {
                // 一時停止の保存は即座に確定せず、猶予を持たせる (v0.3.6)。
                // 電源を切る直前・起動直後に一時停止が記録されても、
                // 猶予の間に電源が落ちれば確定せず「再生中だった」記録が残る。
                schedulePausedSave(s.sourcePkg);
            }
            // それ以外の一時停止セッション (幽霊セッション等) では保存状態を上書きしない
        }
        if (s.hasSession && s.isPlaying()) {
            // 再生が戻ったら見張り役のエピソードをリセットする
            watchdogEpisode++;
            watchdogSent = false;
        } else if (wasPlaying && s.hasSession
                && s.state == PlaybackState.STATE_PAUSED
                && !lastKnownPkg.isEmpty() && lastKnownPkg.equals(s.sourcePkg)) {
            onUnexpectedPause(s.sourcePkg);
        }
        if (s.hasSession) {
            lastKnownState = s.state;
            lastKnownPkg = s.sourcePkg;
        }
        // 歌詞: 曲が変わった時だけ取得が走るよう、スナップショットを渡す (v0.3.0)
        LyricsManager.onTrackChanged(appCtx, s);
    }

    // ---- 一時停止保存の猶予 (v0.3.6) ----
    // 「一時停止で終わっていた」という保存を即確定すると、電源を切る直前に
    // 音楽アプリが一時停止状態になった (AI BOX の電源断まわり等) だけで
    // 起動時再開が永久に見送られてしまう。そこで一時停止の保存は
    // PAUSED_SAVE_DELAY_MS だけ遅らせ、その間に再生が戻れば取り消す。
    // 猶予の間にプロセスが終了 (電源断) すれば、予約はメモリ上だけの
    // ものなので自然に消え、「再生中だった」記録が残る。

    private static final long PAUSED_SAVE_DELAY_MS = 20_000;
    private static String pendingPausedPkg = null;
    private static final Runnable PAUSED_SAVE_RUNNABLE = () -> commitPausedSave();

    private static void schedulePausedSave(String pkg) {
        if (pkg == null || pkg.isEmpty()) return;
        if (pkg.equals(pendingPausedPkg)) return; // 予約済みなら最初の予約を維持する
        cancelPendingPausedSave();
        pendingPausedPkg = pkg;
        MAIN.postDelayed(PAUSED_SAVE_RUNNABLE, PAUSED_SAVE_DELAY_MS);
    }

    private static void cancelPendingPausedSave() {
        if (pendingPausedPkg != null) {
            MAIN.removeCallbacks(PAUSED_SAVE_RUNNABLE);
            pendingPausedPkg = null;
        }
    }

    /** 猶予が明けた時点で、まだ同じアプリが一時停止中のままなら保存を確定する。 */
    private static synchronized void commitPausedSave() {
        String pkg = pendingPausedPkg;
        pendingPausedPkg = null;
        if (pkg == null || appCtx == null) return;
        Snapshot s = snapshot(appCtx);
        if (!s.hasSession) return;          // セッションが消えたら「再生中だった」記録を残す
        if (s.isPlaying()) return;          // 再生が戻っていたら確定しない
        if (!pkg.equals(s.sourcePkg)) return;
        if (!MusicSettings.isTargetPkg(appCtx, pkg)) return;
        MusicSettings.saveLastState(appCtx, false, pkg);
    }

    /** 自分以外が止めたとみられる一時停止を検出した時。見張りを開始する。 */
    private static void onUnexpectedPause(String pkg) {
        Context ctx = appCtx;
        if (ctx == null) return;
        if (!MusicSettings.isInterruptResumeEnabled(ctx)) return;
        // 直近6秒以内に自アプリから一時停止していたら、それが原因とみなす
        if (MusicSettings.isSelfPauseRecent(ctx, 6_000)) return;
        final int episode = ++watchdogEpisode;
        watchdogSent = false;
        MAIN.postDelayed(() -> watchdogCheck(episode, pkg), 3_000);
        MAIN.postDelayed(() -> watchdogCheck(episode, pkg), 8_000);
    }

    /**
     * 見張り役の確認 (停止から約3秒後・約8秒後)。
     * 同じセッションがまだ一時停止中で、他のセッションも再生していない場合に限り、
     * 同じ停止エピソードでは1回だけ play を送る。
     */
    private static synchronized void watchdogCheck(int episode, String pkg) {
        if (episode != watchdogEpisode || watchdogSent) return;
        Context ctx = appCtx;
        if (ctx == null) return;
        if (!MusicSettings.isInterruptResumeEnabled(ctx)) return;
        Snapshot s = snapshot(ctx);
        if (!s.hasSession || s.isPlaying()) return;      // 既に戻った / セッション消滅
        if (s.state != PlaybackState.STATE_PAUSED) return;
        if (!pkg.equals(s.sourcePkg)) return;            // 別のセッションに切り替わった
        if (anyTargetSessionPlaying(ctx, pkg)) return;   // 他の対象セッションが再生中なら邪魔しない
        MediaController c = controller;
        if (c == null || !pkg.equals(c.getPackageName())) return;
        try {
            c.getTransportControls().play();
        } catch (RuntimeException ignored) {
        }
        watchdogSent = true;
        delayedRefresh();
    }

    private static void notifyChanged() {
        trackState();
        List<UiListener> copy;
        synchronized (UI_LISTENERS) {
            copy = new ArrayList<>(UI_LISTENERS);
        }
        for (UiListener l : copy) {
            try {
                l.onMediaChanged();
            } catch (RuntimeException ignored) {
            }
        }
        if (appCtx != null) {
            MusicUpdater.updateAll(appCtx);
        }
    }

    private static MediaSessionManager manager(Context ctx) {
        return (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
    }

    private static ComponentName listenerComponent(Context ctx) {
        return new ComponentName(ctx, MediaListenerService.class);
    }

    /** 通知アクセスが許可されているか (設定値の文字列で判定)。 */
    public static boolean hasNotificationAccess(Context ctx) {
        String enabled = android.provider.Settings.Secure.getString(
                ctx.getContentResolver(), "enabled_notification_listeners");
        if (enabled == null) return false;
        String flat = listenerComponent(ctx).flattenToString();
        String flatShort = listenerComponent(ctx).flattenToShortString();
        for (String part : enabled.split(":")) {
            if (part.equals(flat) || part.equals(flatShort)) return true;
        }
        return false;
    }

    /** ジャケット画像を最大 maxPx に縮小したコピーを返す (RemoteViews のメモリ対策)。 */
    public static Bitmap shrink(Bitmap src, int maxPx) {
        if (src == null) return null;
        int w = src.getWidth();
        int h = src.getHeight();
        if (w <= maxPx && h <= maxPx) return src;
        float scale = (float) maxPx / Math.max(w, h);
        int nw = Math.max(1, Math.round(w * scale));
        int nh = Math.max(1, Math.round(h * scale));
        try {
            return Bitmap.createScaledBitmap(src, nw, nh, true);
        } catch (RuntimeException e) {
            return src;
        }
    }
}
