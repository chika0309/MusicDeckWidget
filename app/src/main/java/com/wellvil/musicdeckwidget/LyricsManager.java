package com.wellvil.musicdeckwidget;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 歌詞の状態管理。
 * - 曲が変わった時だけ LRCLIB へ非同期に取得しに行き、結果は LyricsCache に保存する。
 * - 同期歌詞 (LRC) は行ごとの時刻にパースして保持し、再生位置から現在の行を引ける。
 * - ウィジェット向けに、再生中だけ1秒間隔でワイドウィジェットを再描画するタイマーを持つ
 *   (一時停止中は止まる)。
 */
public final class LyricsManager {

    public interface Listener {
        void onLyricsChanged();
    }

    public static final int STATE_OFF = 0;      // 設定 OFF
    public static final int STATE_IDLE = 1;     // 対象の曲が無い
    public static final int STATE_LOADING = 2;  // 取得中
    public static final int STATE_SYNCED = 3;   // 同期歌詞あり
    public static final int STATE_PLAIN = 4;    // プレーン歌詞のみ
    public static final int STATE_NOT_FOUND = 5;
    public static final int STATE_ERROR = 6;

    /** 同期歌詞の1行。 */
    public static final class Line {
        public final long timeMs;
        public final String text;

        Line(long timeMs, String text) {
            this.timeMs = timeMs;
            this.text = text;
        }
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final List<Listener> LISTENERS = new ArrayList<>();

    /** ウィジェットの歌詞行を進める間隔 (再生中のみ)。v0.3.2 で 3秒 → 1秒に短縮。 */
    private static final long WIDGET_TICK_MS = 1_000;

    /** 歌詞のタイミング調整オフセット (ミリ秒)。設定から読み込んで保持する (v0.3.2)。 */
    private static long offsetMs = 0;

    private static String currentKey = "";
    private static int state = STATE_IDLE;
    private static List<Line> lines = new ArrayList<>();
    private static String plainText = "";
    private static boolean fetchInFlight = false;

    private static boolean widgetTickerRunning = false;
    private static final Runnable WIDGET_TICK = new Runnable() {
        @Override
        public void run() {
            Context ctx = lastCtx;
            if (ctx == null) {
                widgetTickerRunning = false;
                return;
            }
            MediaHub.Snapshot s = MediaHub.snapshot(ctx);
            if (s.hasSession && s.isPlaying()
                    && MusicSettings.isLyricsEnabled(ctx)
                    && state == STATE_SYNCED) {
                MusicUpdater.updateAll(ctx);
                MAIN.postDelayed(this, WIDGET_TICK_MS);
            } else {
                widgetTickerRunning = false;
            }
        }
    };
    private static Context lastCtx;

    private LyricsManager() {
    }

    // ---- リスナー ----

    public static void addListener(Listener l) {
        synchronized (LISTENERS) {
            if (!LISTENERS.contains(l)) LISTENERS.add(l);
        }
    }

    public static void removeListener(Listener l) {
        synchronized (LISTENERS) {
            LISTENERS.remove(l);
        }
    }

    private static void notifyListeners() {
        List<Listener> copy;
        synchronized (LISTENERS) {
            copy = new ArrayList<>(LISTENERS);
        }
        for (Listener l : copy) {
            try {
                l.onLyricsChanged();
            } catch (RuntimeException ignored) {
            }
        }
    }

    // ---- 状態参照 ----

    public static synchronized int getState() {
        return state;
    }

    public static synchronized List<Line> getLines() {
        return new ArrayList<>(lines);
    }

    public static synchronized String getPlainText() {
        return plainText;
    }

    public static synchronized String getCurrentKey() {
        return currentKey;
    }

    /** 設定のタイミング調整オフセットを読み直す (設定変更時に呼ぶ、v0.3.2)。 */
    public static synchronized void refreshOffset(Context ctx) {
        if (ctx != null) offsetMs = MusicSettings.getLyricsOffsetMs(ctx);
    }

    /** 現在のタイミング調整オフセット (ミリ秒)。 */
    public static synchronized long getOffsetMs() {
        return offsetMs;
    }

    /**
     * 再生位置に対応する行のインデックス。同期歌詞が無い／開始前は -1。
     * 現在行は「再生位置 + タイミング調整オフセット」で決める (v0.3.2)。
     */
    public static synchronized int currentLineIndex(long positionMs) {
        if (state != STATE_SYNCED || lines.isEmpty()) return -1;
        long pos = positionMs + offsetMs;
        int idx = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).timeMs <= pos) idx = i;
            else break;
        }
        return idx;
    }

    /** ウィジェット表示用: 再生位置に対応する現在の行テキスト。無ければ null。 */
    public static synchronized String currentLineText(long positionMs) {
        int idx = currentLineIndex(positionMs);
        if (idx < 0) {
            // 歌い出し前は最初の行を出す (何も出ないより分かりやすい)
            if (state == STATE_SYNCED && !lines.isEmpty()) return lines.get(0).text;
            return null;
        }
        return lines.get(idx).text;
    }

    /** 次の行のテキスト (オーバーラップ表示の歌詞2行目用、v0.4.1)。無ければ null。 */
    public static synchronized String nextLineText(long positionMs) {
        if (state != STATE_SYNCED || lines.isEmpty()) return null;
        int idx = currentLineIndex(positionMs);
        int cur = Math.max(idx, 0); // 歌い出し前は1行目が現在行扱い
        int next = cur + 1;
        return next < lines.size() ? lines.get(next).text : null;
    }

    // ---- 曲の変化への追随 ----

    /**
     * MediaHub の変化通知のたびに呼ばれる。
     * 曲 (曲名＋アーティスト) が変わった時だけ取得を開始する。
     */
    public static synchronized void onTrackChanged(Context ctx, MediaHub.Snapshot s) {
        if (ctx == null) return;
        lastCtx = ctx.getApplicationContext();
        offsetMs = MusicSettings.getLyricsOffsetMs(ctx);
        if (!MusicSettings.isLyricsEnabled(ctx)) {
            if (state != STATE_OFF) {
                state = STATE_OFF;
                currentKey = "";
                lines = new ArrayList<>();
                plainText = "";
                notifyListeners();
            }
            stopWidgetTicker();
            return;
        }
        if (s == null || !s.hasSession || s.title == null || s.title.trim().isEmpty()) {
            if (state != STATE_IDLE) {
                state = STATE_IDLE;
                currentKey = "";
                lines = new ArrayList<>();
                plainText = "";
                notifyListeners();
            }
            stopWidgetTicker();
            return;
        }
        String key = LyricsCache.keyOf(s.title, s.artist);
        if (!key.equals(currentKey)) {
            currentKey = key;
            lines = new ArrayList<>();
            plainText = "";
            // キャッシュがあれば即反映、無ければ取得開始
            LrcLib.Result cached = LyricsCache.get(ctx, key);
            if (cached != null) {
                applyResult(cached);
            } else {
                state = STATE_LOADING;
                notifyListeners();
                startFetch(ctx, key, s.title, s.artist, s.album, s.durationMs);
            }
        }
        updateWidgetTicker(ctx, s);
    }

    /** 設定トグルが切り替わった時に呼ぶ (現在の曲で再評価する)。 */
    public static synchronized void onSettingsChanged(Context ctx) {
        if (ctx == null) return;
        // キーをリセットして次の onTrackChanged で取り直させる
        currentKey = "";
        state = STATE_IDLE;
        MediaHub.Snapshot s = MediaHub.snapshot(ctx);
        onTrackChanged(ctx, s);
        MusicUpdater.updateAll(ctx);
    }

    private static void startFetch(Context ctx, final String key, final String title,
                                   final String artist, final String album, final long durationMs) {
        if (fetchInFlight) {
            // 前の取得が終わるまで待つ代わりに、完了後に現在のキーで取り直す
            // (startFetch は完了コールバックから再試行される)
            pendingRetry = true;
            return;
        }
        fetchInFlight = true;
        final Context app = ctx.getApplicationContext();
        Thread t = new Thread(() -> {
            LrcLib.Result r = LrcLib.fetch(title, artist, album, durationMs);
            LyricsCache.put(app, key, r);
            MAIN.post(() -> onFetchDone(key, r));
        }, "lrclib-fetch");
        t.setDaemon(true);
        t.start();
    }

    private static boolean pendingRetry = false;

    private static synchronized void onFetchDone(String key, LrcLib.Result r) {
        fetchInFlight = false;
        if (key.equals(currentKey)) {
            applyResult(r);
        }
        if (pendingRetry) {
            pendingRetry = false;
            // 取得中に曲が変わっていたら、現在の曲で取り直す
            Context ctx = lastCtx;
            if (ctx != null && state == STATE_LOADING) {
                MediaHub.Snapshot s = MediaHub.snapshot(ctx);
                if (s.hasSession) {
                    String curKey = LyricsCache.keyOf(s.title, s.artist);
                    if (curKey.equals(currentKey)) {
                        LrcLib.Result cached = LyricsCache.get(ctx, curKey);
                        if (cached != null) applyResult(cached);
                        else startFetch(ctx, curKey, s.title, s.artist, s.album, s.durationMs);
                    }
                }
            }
        }
        // ウィジェットにも反映する
        if (lastCtx != null) {
            MusicUpdater.updateAll(lastCtx);
            MediaHub.Snapshot s = MediaHub.snapshot(lastCtx);
            updateWidgetTicker(lastCtx, s);
        }
    }

    private static synchronized void applyResult(LrcLib.Result r) {
        if (r == null) {
            state = STATE_ERROR;
            lines = new ArrayList<>();
            plainText = "";
        } else if (r.status == LrcLib.STATUS_SYNCED) {
            lines = parseLrc(r.synced);
            plainText = r.plain == null ? "" : r.plain;
            state = lines.isEmpty() ? STATE_PLAIN : STATE_SYNCED;
            if (state == STATE_PLAIN && plainText.trim().isEmpty() && r.synced != null) {
                // パースできなかった場合は同期テキストをそのまま全文表示に回す
                plainText = stripTimestamps(r.synced);
            }
        } else if (r.status == LrcLib.STATUS_PLAIN) {
            lines = new ArrayList<>();
            plainText = r.plain == null ? "" : r.plain;
            state = STATE_PLAIN;
        } else if (r.status == LrcLib.STATUS_ERROR) {
            state = STATE_ERROR;
            lines = new ArrayList<>();
            plainText = "";
        } else {
            state = STATE_NOT_FOUND;
            lines = new ArrayList<>();
            plainText = "";
        }
        notifyListeners();
    }

    // ---- ウィジェット用タイマー ----

    private static void updateWidgetTicker(Context ctx, MediaHub.Snapshot s) {
        if (s != null && s.hasSession && s.isPlaying() && state == STATE_SYNCED) {
            if (!widgetTickerRunning) {
                widgetTickerRunning = true;
                MAIN.postDelayed(WIDGET_TICK, WIDGET_TICK_MS);
            }
        } else {
            stopWidgetTicker();
        }
    }

    private static void stopWidgetTicker() {
        widgetTickerRunning = false;
        MAIN.removeCallbacks(WIDGET_TICK);
    }

    // ---- LRC パース ----

    private static final Pattern TS_PATTERN =
            Pattern.compile("\\[(\\d{1,2}):(\\d{2})(?:[.:](\\d{1,3}))?\\]");

    /** LRC形式テキストを行リスト (時刻昇順) に変換する。 */
    public static List<Line> parseLrc(String lrc) {
        List<Line> out = new ArrayList<>();
        if (lrc == null) return out;
        for (String rawLine : lrc.split("\n")) {
            String line = rawLine.trim();
            if (line.isEmpty()) continue;
            Matcher m = TS_PATTERN.matcher(line);
            List<Long> times = new ArrayList<>();
            int lastEnd = 0;
            while (m.find()) {
                if (m.start() != lastEnd && !times.isEmpty()) break;
                // 行頭に連続するタイムスタンプだけを拾う
                if (m.start() != lastEnd) break;
                long min = Long.parseLong(m.group(1));
                long sec = Long.parseLong(m.group(2));
                long fracMs = 0;
                String frac = m.group(3);
                if (frac != null) {
                    if (frac.length() == 1) fracMs = Long.parseLong(frac) * 100;
                    else if (frac.length() == 2) fracMs = Long.parseLong(frac) * 10;
                    else fracMs = Long.parseLong(frac);
                }
                times.add((min * 60 + sec) * 1000 + fracMs);
                lastEnd = m.end();
            }
            if (times.isEmpty()) continue;
            String text = line.substring(lastEnd).trim();
            for (Long t : times) out.add(new Line(t, text));
        }
        out.sort((a, b) -> Long.compare(a.timeMs, b.timeMs));
        return out;
    }

    /** タイムスタンプを取り除いた全文 (パース失敗時のフォールバック用)。 */
    private static String stripTimestamps(String lrc) {
        if (lrc == null) return "";
        return TS_PATTERN.matcher(lrc).replaceAll("").trim();
    }
}
