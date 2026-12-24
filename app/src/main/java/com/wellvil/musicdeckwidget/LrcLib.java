package com.wellvil.musicdeckwidget;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * LRCLIB (https://lrclib.net) から歌詞を取得する。
 * APIキー不要。User-Agent にはアプリ名と版数を含める (LRCLIB の作法)。
 *
 * 取得の流れ:
 * 1. /api/get (track_name, artist_name, album_name, duration秒) で正確一致を引く。
 *    見つかれば syncedLyrics (LRC形式) を優先し、無ければ plainLyrics を使う。
 * 2. 見つからなければ /api/search (track_name, artist_name) で候補を引き、
 *    曲名・アーティストの近さと「同期歌詞があること」「長さの近さ」で採点して最良の1件を採用する。
 */
public final class LrcLib {

    public static final int STATUS_ERROR = -1;
    public static final int STATUS_NONE = 0;
    public static final int STATUS_SYNCED = 1;
    public static final int STATUS_PLAIN = 2;

    private static final String BASE = "https://lrclib.net";
    private static final String USER_AGENT = "MusicWidget/0.3.5 (wellvil)";
    private static final int TIMEOUT_MS = 10_000;

    public static final class Result {
        public int status = STATUS_NONE;
        public String synced = "";
        public String plain = "";
        public String matchedTitle = "";
        public String matchedArtist = "";
    }

    private LrcLib() {
    }

    /** 曲情報から歌詞を取得する (ネットワーク処理。必ずワーカースレッドから呼ぶ)。 */
    public static Result fetch(String title, String artist, String album, long durationMs) {
        Result r = new Result();
        if (title == null || title.trim().isEmpty()) {
            r.status = STATUS_NONE;
            return r;
        }
        try {
            // 1) /api/get で正確一致を試す (duration が分かる場合のみ必須パラメータが揃う)
            if (durationMs > 0) {
                long durationSec = Math.max(1, Math.round(durationMs / 1000.0));
                String url = BASE + "/api/get?track_name=" + enc(title)
                        + "&artist_name=" + enc(artist == null ? "" : artist)
                        + "&album_name=" + enc(album == null ? "" : album)
                        + "&duration=" + durationSec;
                HttpResult http = httpGet(url);
                if (http.code == 200 && http.body != null) {
                    JSONObject obj = new JSONObject(http.body);
                    Result got = fromJson(obj);
                    if (got.status != STATUS_NONE) return got;
                } else if (http.code != 404 && http.code != 200) {
                    // 404 は「見つからない」として検索に進む。それ以外の異常はエラー扱い
                    if (http.code < 0) {
                        r.status = STATUS_ERROR;
                        return r;
                    }
                }
            }
            // 2) /api/search で候補から最良のものを選ぶ
            String url = BASE + "/api/search?track_name=" + enc(title)
                    + "&artist_name=" + enc(artist == null ? "" : artist);
            HttpResult http = httpGet(url);
            if (http.code < 0) {
                r.status = STATUS_ERROR;
                return r;
            }
            if (http.code == 200 && http.body != null) {
                JSONArray arr = new JSONArray(http.body);
                Result best = pickBest(arr, title, artist, durationMs);
                if (best != null) return best;
            }
            r.status = STATUS_NONE;
            return r;
        } catch (Exception e) {
            r.status = STATUS_ERROR;
            return r;
        }
    }

    /** LRCLIB の1レコード (JSON) を Result に変換する。歌詞が無ければ STATUS_NONE。 */
    private static Result fromJson(JSONObject obj) {
        Result r = new Result();
        String synced = obj.optString("syncedLyrics", "");
        String plain = obj.optString("plainLyrics", "");
        if (synced == null || synced.equals("null")) synced = "";
        if (plain == null || plain.equals("null")) plain = "";
        r.matchedTitle = obj.optString("trackName", obj.optString("name", ""));
        r.matchedArtist = obj.optString("artistName", "");
        if (!synced.trim().isEmpty()) {
            r.status = STATUS_SYNCED;
            r.synced = synced;
            r.plain = plain;
        } else if (!plain.trim().isEmpty()) {
            r.status = STATUS_PLAIN;
            r.plain = plain;
        } else {
            r.status = STATUS_NONE;
        }
        return r;
    }

    /** /api/search の候補配列から、曲名・アーティストの近さ等で採点して最良の1件を選ぶ。 */
    private static Result pickBest(JSONArray arr, String title, String artist, long durationMs) {
        Result best = null;
        int bestScore = -1;
        String wantTitle = normalize(title);
        String wantArtist = normalize(artist);
        long wantDurSec = durationMs > 0 ? Math.round(durationMs / 1000.0) : -1;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject obj = arr.optJSONObject(i);
            if (obj == null) continue;
            Result cand = fromJson(obj);
            if (cand.status == STATUS_NONE) continue; // 歌詞が無い候補は採用しない
            int score = 0;
            String ct = normalize(cand.matchedTitle);
            String ca = normalize(cand.matchedArtist);
            if (!wantTitle.isEmpty()) {
                if (ct.equals(wantTitle)) score += 100;
                else if (ct.contains(wantTitle) || wantTitle.contains(ct)) score += 50;
            }
            if (!wantArtist.isEmpty()) {
                if (ca.equals(wantArtist)) score += 100;
                else if (ca.contains(wantArtist) || wantArtist.contains(ca)) score += 50;
            }
            if (cand.status == STATUS_SYNCED) score += 30; // 同期歌詞があるものを優先
            if (wantDurSec > 0 && obj.has("duration")) {
                double diff = Math.abs(obj.optDouble("duration", -1) - wantDurSec);
                if (diff <= 5) score += 20;
                else if (diff <= 15) score += 10;
            }
            if (score > bestScore) {
                bestScore = score;
                best = cand;
            }
        }
        return best;
    }

    private static String normalize(String s) {
        if (s == null) return "";
        return s.trim().toLowerCase(java.util.Locale.ROOT);
    }

    private static String enc(String s) throws Exception {
        return URLEncoder.encode(s == null ? "" : s, "UTF-8");
    }

    private static final class HttpResult {
        int code = -1;
        String body;
    }

    private static HttpResult httpGet(String urlStr) {
        HttpResult res = new HttpResult();
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setRequestProperty("Accept", "application/json");
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            res.code = conn.getResponseCode();
            InputStream in = res.code >= 200 && res.code < 300
                    ? conn.getInputStream() : conn.getErrorStream();
            if (in != null) {
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line).append('\n');
                }
                res.body = sb.toString();
            }
        } catch (Exception e) {
            res.code = -1;
            res.body = null;
        } finally {
            if (conn != null) conn.disconnect();
        }
        return res;
    }
}
