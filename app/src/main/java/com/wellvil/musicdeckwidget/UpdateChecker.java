package com.wellvil.musicdeckwidget;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;

import java.net.HttpURLConnection;
import java.net.URL;

/**
 * アップデート確認 (v0.5.5、WeatherDeck v0.5.1 の試作を展開)。
 * GitHub Releases の最新版を照会し、自分のバージョンより新しければ
 * 覚えておく。ウィジェットの ⚙ が金色になるのと、設定画面の表示が
 * その印を見る。通知は使わない (AI BOX では通知が出ないことが多いため)。
 *
 * 照会はリスナーサービスのハートビートとアプリ起動時に相乗りし、成功時は12時間に1回まで、
 * 失敗時は1時間に1回までに絞る。通信量は数KB。
 *
 * v0.5.6: TextDeck v0.7.2〜v0.7.3 で直した修正を展開。
 * - 照会結果の種別 (成功・更新あり／成功・最新／失敗) と失敗理由
 *   (HTTP コード) を保存し、照会に失敗した時に「最新版です」と
 *   誤って表示しないようにした。
 * - 照会先を GitHub API (api.github.com) から通常の Web ページに変更。
 *   未認証 API は IP 単位で 60回/時間のレート制限があり、モバイル回線の
 *   共有 IP では枯渇して照会が失敗し続けたため。releases/latest への
 *   アクセスは最新 Release へリダイレクトされるので、その Location
 *   ヘッダー (…/releases/tag/vX.Y.Z) から最新版のタグを取り出す。
 */
public final class UpdateChecker {

    private static final String PREFS = "update_check";
    /** 照会先 = ダウンロードページと同じ releases/latest (リダイレクトで最新版を引く)。 */
    public static final String RELEASES_URL =
            "https://github.com/chika0309/MusicDeckWidget/releases/latest";
    private static final long INTERVAL_OK_MS = 12L * 60L * 60L * 1000L;
    private static final long INTERVAL_FAIL_MS = 60L * 60L * 1000L;

    /** 直近の照会結果の種別 (失敗と「本当に最新」を区別するために保存する)。 */
    public static final int RESULT_NONE = 0;
    public static final int RESULT_OK_UPDATE = 1;
    public static final int RESULT_OK_LATEST = 2;
    public static final int RESULT_FAIL = 3;

    private UpdateChecker() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static String currentVersion(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return pi.versionName != null ? pi.versionName : "0.0.0";
        } catch (Exception e) {
            return "0.0.0";
        }
    }

    public static boolean hasUpdate(Context ctx) {
        // 保存済みの最新版と、現在の自分の版をその場で比べ直す。
        // アプリを更新した直後は両者が一致するので、古い「更新あり」を
        // 引きずって金色のままになることがない (全Deck共通の直し)。
        String latest = prefs(ctx).getString("latest_version", "");
        if (latest == null || latest.isEmpty()) return false;
        return compareVersions(latest, currentVersion(ctx)) > 0;
    }

    public static String latestVersion(Context ctx) {
        return prefs(ctx).getString("latest_version", "");
    }

    public static String latestUrl(Context ctx) {
        String u = prefs(ctx).getString("latest_url", "");
        return (u == null || u.isEmpty()) ? RELEASES_URL : u;
    }

    public static long lastCheckAt(Context ctx) {
        return prefs(ctx).getLong("last_check_at", 0);
    }

    /** 直近の照会結果の種別 (RESULT_*)。まだ照会していなければ RESULT_NONE。 */
    public static int lastResult(Context ctx) {
        return prefs(ctx).getInt("last_result", RESULT_NONE);
    }

    /** 直近の照会が失敗した時の HTTP ステータスコード。取れなかった場合は 0。 */
    public static int lastHttpCode(Context ctx) {
        return prefs(ctx).getInt("last_http_code", 0);
    }

    /** 直近の照会が失敗した時刻 (ミリ秒)。失敗が無ければ 0。 */
    public static long lastFailAt(Context ctx) {
        return prefs(ctx).getLong("last_fail_at", 0);
    }

    /** 間隔が来ていれば裏側で確認する (ワーカースレッドを起こすだけ)。 */
    public static void maybeCheckAsync(Context ctx) {
        long nextDue = prefs(ctx).getLong("next_due", 0);
        if (System.currentTimeMillis() < nextDue) return;
        final Context app = ctx.getApplicationContext();
        new Thread(() -> check(app), "update-check").start();
    }

    /** 間隔を無視して今すぐ確認する。終わったら onDone を (作業スレッドで) 呼ぶ。 */
    public static void checkNowAsync(Context ctx, Runnable onDone) {
        final Context app = ctx.getApplicationContext();
        new Thread(() -> {
            check(app);
            if (onDone != null) onDone.run();
        }, "update-check-now").start();
    }

    /**
     * 実際に照会する (ワーカースレッドで呼ぶこと)。
     * 結果は prefs に保存し、更新あり/なしが変わったらウィジェットを描き直す。
     */
    static void check(Context ctx) {
        boolean ok = false;
        boolean changed = false;
        boolean availNow = false;
        int httpCode = 0;
        try {
            // releases/latest へのリダイレクト先 (Location) から
            // 最新版のタグを取り出す。API は使わない。
            String tagUrl = null;
            HttpURLConnection conn = (HttpURLConnection) new URL(RELEASES_URL).openConnection();
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(10000);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent", "MusicDeckWidget-Android");
            httpCode = conn.getResponseCode();
            if (httpCode == HttpURLConnection.HTTP_MOVED_PERM
                    || httpCode == HttpURLConnection.HTTP_MOVED_TEMP
                    || httpCode == HttpURLConnection.HTTP_SEE_OTHER
                    || httpCode == 307 || httpCode == 308) {
                String loc = conn.getHeaderField("Location");
                if (loc != null && !loc.isEmpty()) {
                    // Location が相対パスでも絶対 URL に直す
                    tagUrl = new URL(new URL(RELEASES_URL), loc).toString();
                }
            }
            conn.disconnect();
            if (tagUrl == null) {
                // フォールバック: リダイレクトを辿った最終 URL からタグを取る
                HttpURLConnection c2 = (HttpURLConnection) new URL(RELEASES_URL).openConnection();
                c2.setConnectTimeout(10000);
                c2.setReadTimeout(10000);
                c2.setInstanceFollowRedirects(true);
                c2.setRequestProperty("User-Agent", "MusicDeckWidget-Android");
                int code2 = c2.getResponseCode();
                if (code2 == HttpURLConnection.HTTP_OK) {
                    httpCode = code2;
                    tagUrl = c2.getURL().toString();
                }
                c2.disconnect();
            }
            String latest = tagUrl != null ? tagFromUrl(tagUrl) : "";
            if (!latest.isEmpty()) {
                boolean avail = compareVersions(latest, currentVersion(ctx)) > 0;
                SharedPreferences p = prefs(ctx);
                changed = avail != p.getBoolean("update_available", false);
                p.edit()
                        .putString("latest_version", latest)
                        .putString("latest_url", tagUrl)
                        .putBoolean("update_available", avail)
                        .apply();
                availNow = avail;
                ok = true;
            }
        } catch (Exception ignored) {
        }
        long now = System.currentTimeMillis();
        // 直近の照会結果 (種別・HTTPコード・失敗時刻) を保存する。
        // 失敗時は update_available を触らない (前回の成功結果を保持し、
        // 失敗で金色⚙が誤って立つことも消えることもない)。
        SharedPreferences.Editor ed = prefs(ctx).edit()
                .putLong("last_check_at", now)
                .putLong("next_due", now + (ok ? INTERVAL_OK_MS : INTERVAL_FAIL_MS));
        if (ok) {
            ed.putInt("last_result", availNow ? RESULT_OK_UPDATE : RESULT_OK_LATEST)
                    .putInt("last_http_code", 0)
                    .putLong("last_fail_at", 0);
        } else {
            ed.putInt("last_result", RESULT_FAIL)
                    .putInt("last_http_code", httpCode)
                    .putLong("last_fail_at", now);
        }
        ed.apply();
        if (changed) {
            // ⚙ の色を変えるため、設置済みウィジェットを描き直す (再取得はしない)
            MusicUpdater.updateAll(ctx);
        }
    }

    /**
     * "https://github.com/chika0309/MusicDeckWidget/releases/tag/vX.Y.Z" のような
     * URL から版数 ("X.Y.Z") を取り出す。形式が違えば空文字。
     */
    private static String tagFromUrl(String url) {
        String marker = "/releases/tag/";
        int i = url.indexOf(marker);
        if (i < 0) return "";
        String tag = url.substring(i + marker.length());
        int cut = tag.length();
        int q = tag.indexOf('?');
        if (q >= 0 && q < cut) cut = q;
        int f = tag.indexOf('#');
        if (f >= 0 && f < cut) cut = f;
        int s = tag.indexOf('/');
        if (s >= 0 && s < cut) cut = s;
        tag = tag.substring(0, cut).trim();
        if (tag.startsWith("v")) tag = tag.substring(1);
        return tag;
    }

    /** "0.5.1" のようなドット区切り数値の比較。a>b で正、a<b で負、同等で 0。 */
    static int compareVersions(String a, String b) {
        String[] pa = a.split("\\.");
        String[] pb = b.split("\\.");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            int va = i < pa.length ? parsePart(pa[i]) : 0;
            int vb = i < pb.length ? parsePart(pb[i]) : 0;
            if (va != vb) return va - vb;
        }
        return 0;
    }

    private static int parsePart(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }
}
