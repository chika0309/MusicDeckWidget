package com.wellvil.musicdeckwidget;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 歌詞の取得結果を端末内にキャッシュする (曲名＋アーティストをキー)。
 * 同期歌詞・プレーン歌詞だけでなく「見つからなかった」という結果も保存し、
 * 同じ曲で LRCLIB へ再取得しに行かないようにする。容量は小さく保ち、
 * エントリが増えたら古いものから間引く。
 */
public final class LyricsCache {

    private static final String PREFS = "lyrics_cache";
    private static final int MAX_ENTRIES = 60;

    private LyricsCache() {
    }

    /** キャッシュキー (曲名＋アーティスト、正規化済み)。 */
    public static String keyOf(String title, String artist) {
        String t = title == null ? "" : title.trim().toLowerCase(Locale.ROOT);
        String a = artist == null ? "" : artist.trim().toLowerCase(Locale.ROOT);
        return t + "\n" + a;
    }

    /** キャッシュがあれば Result を返す。無ければ null。 */
    public static LrcLib.Result get(Context ctx, String key) {
        if (ctx == null || key == null || key.isEmpty()) return null;
        SharedPreferences p = prefs(ctx);
        String raw = p.getString(prefKey(key), null);
        if (raw == null) return null;
        try {
            JSONObject obj = new JSONObject(raw);
            // ハッシュ衝突で別曲の歌詞を返さないよう、元のキーを照合する
            if (!key.equals(obj.optString("key", ""))) return null;
            LrcLib.Result r = new LrcLib.Result();
            r.status = obj.optInt("st", LrcLib.STATUS_NONE);
            r.synced = obj.optString("sy", "");
            r.plain = obj.optString("pl", "");
            r.matchedTitle = obj.optString("mt", "");
            r.matchedArtist = obj.optString("ma", "");
            return r;
        } catch (Exception e) {
            return null;
        }
    }

    /** 取得結果を保存する (エラーは保存しない。次回に再試行できるように)。 */
    public static void put(Context ctx, String key, LrcLib.Result r) {
        if (ctx == null || key == null || key.isEmpty() || r == null) return;
        if (r.status == LrcLib.STATUS_ERROR) return;
        try {
            JSONObject obj = new JSONObject();
            obj.put("key", key);
            obj.put("st", r.status);
            obj.put("sy", r.synced == null ? "" : r.synced);
            obj.put("pl", r.plain == null ? "" : r.plain);
            obj.put("mt", r.matchedTitle == null ? "" : r.matchedTitle);
            obj.put("ma", r.matchedArtist == null ? "" : r.matchedArtist);
            obj.put("ts", System.currentTimeMillis());
            SharedPreferences p = prefs(ctx);
            p.edit().putString(prefKey(key), obj.toString()).apply();
            prune(p);
        } catch (Exception ignored) {
        }
    }

    /** 古いエントリから間引いて MAX_ENTRIES 以下に保つ。 */
    private static void prune(SharedPreferences p) {
        try {
            Map<String, ?> all = p.getAll();
            if (all.size() <= MAX_ENTRIES) return;
            List<String> keys = new ArrayList<>();
            List<Long> times = new ArrayList<>();
            for (Map.Entry<String, ?> e : all.entrySet()) {
                long ts = 0;
                Object v = e.getValue();
                if (v instanceof String) {
                    try {
                        ts = new JSONObject((String) v).optLong("ts", 0);
                    } catch (Exception ignored) {
                    }
                }
                keys.add(e.getKey());
                times.add(ts);
            }
            SharedPreferences.Editor ed = p.edit();
            int removeCount = all.size() - MAX_ENTRIES;
            for (int n = 0; n < removeCount; n++) {
                int oldest = 0;
                for (int i = 1; i < times.size(); i++) {
                    if (times.get(i) < times.get(oldest)) oldest = i;
                }
                ed.remove(keys.remove(oldest));
                times.remove(oldest);
            }
            ed.apply();
        } catch (Exception ignored) {
        }
    }

    private static String prefKey(String key) {
        // SharedPreferences のキーに改行を含めないようエンコードする
        return "k_" + Integer.toHexString(key.hashCode()) + "_" + key.length();
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
