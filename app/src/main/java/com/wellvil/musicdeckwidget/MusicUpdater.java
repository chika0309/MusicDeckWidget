package com.wellvil.musicdeckwidget;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.widget.RemoteViews;

/**
 * ウィジェット (ワイド/コンパクト) の描画。
 * 曲の切り替わり・再生状態の変化のたびに MediaHub から呼ばれ即時再描画する。
 */
public final class MusicUpdater {

    /** ウィジェット用ジャケットの最大サイズ (RemoteViews のメモリ制限対策)。 */
    private static final int ART_MAX_PX = 256;

    private MusicUpdater() {
    }

    public static void updateAll(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        MediaHub.Snapshot s = MediaHub.snapshot(app);
        AppWidgetManager mgr = AppWidgetManager.getInstance(app);
        // ワイド表示のパターン (v0.4.1): 0=標準 / 1=オーバーラップ
        boolean overlay = MusicSettings.getWideLayout(app) == 1;
        int wideLayout = overlay ? R.layout.widget_layout_wide_overlay : R.layout.widget_layout_wide;
        renderKind(app, mgr, WideWidgetProvider.class, wideLayout, true, overlay, s);
        renderKind(app, mgr, CompactWidgetProvider.class, R.layout.widget_layout_compact, false, false, s);
    }

    private static void renderKind(Context ctx, AppWidgetManager mgr,
                                   Class<?> providerClass, int layoutId, boolean wide,
                                   boolean overlay, MediaHub.Snapshot s) {
        int[] ids = mgr.getAppWidgetIds(new ComponentName(ctx, providerClass));
        if (ids == null || ids.length == 0) return;
        RemoteViews views = buildViews(ctx, layoutId, wide, overlay, s);
        for (int id : ids) {
            mgr.updateAppWidget(id, views);
        }
    }

    /**
     * ウィジェット背景の角丸 Bitmap (v0.4.4)。
     * ベース色は従来の @drawable/bg_widget (#241B33) と同じ rgb(36,27,51) で、
     * alpha だけを設定 (背景の不透明度 %) から決める。角の丸みは短辺の約9%
     * (従来の 14dp 角丸に相当する見た目)。fitXY で全面に引き伸ばされるため、
     * サイズはアスペクト比の目安として ワイド 480x240 / コンパクト 480x160。
     */
    private static Bitmap bgBitmap(boolean wide, int alphaPct) {
        int w = 480;
        int h = wide ? 240 : 160;
        int alpha = Math.round(alphaPct * 255f / 100f);
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(Color.argb(alpha, 36, 27, 51));
        float radius = Math.min(w, h) * 0.09f;
        canvas.drawRoundRect(new RectF(0, 0, w, h), radius, radius, paint);
        return bmp;
    }

    private static RemoteViews buildViews(Context ctx, int layoutId, boolean wide,
                                          boolean overlay, MediaHub.Snapshot s) {
        RemoteViews v = new RemoteViews(ctx.getPackageName(), layoutId);

        // 背景 (v0.4.4): 不透明度設定を反映した角丸 Bitmap を3レイアウト共通で差し込む
        v.setImageViewBitmap(R.id.iv_bg, bgBitmap(wide, MusicSettings.getBgAlphaPct(ctx)));

        // 本体タップはアプリ画面を開く
        Intent openApp = new Intent(ctx, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        v.setOnClickPendingIntent(R.id.widget_root,
                PendingIntent.getActivity(ctx, 0, openApp, pendingFlags()));

        Bitmap art = MediaHub.shrink(s.art, ART_MAX_PX);
        if (art != null) {
            v.setImageViewBitmap(R.id.img_art, art);
        } else {
            v.setImageViewResource(R.id.img_art, R.drawable.ic_art_placeholder);
        }

        if (s.hasSession) {
            String title = s.title.isEmpty() ? "(曲名なし)" : s.title;
            v.setTextViewText(R.id.tv_title, title);
            if (wide) {
                v.setTextViewText(R.id.tv_artist,
                        s.artist.isEmpty() ? "" : s.artist);
                v.setTextViewText(R.id.tv_source,
                        s.sourceLabel.isEmpty() ? "" : "♪ " + s.sourceLabel);
                // 歌詞: 同期歌詞がある場合は現在の行を1行表示する (v0.3.0)
                // v0.3.2: 歌詞機能が ON でセッションがある時は、間奏などで現在の行が
                // 空の瞬間も行エリアを消さず、空文字列のまま1行分の高さを確保する。
                // 歌詞が無い曲・取得失敗の時も同じ高さにし、ボタン位置が動かないようにする。
                // OFF の時だけ従来どおり詰める (GONE)。
                if (MusicSettings.isLyricsEnabled(ctx)) {
                    String lyricLine = null;
                    String nextLine = null;
                    if (LyricsManager.getState() == LyricsManager.STATE_SYNCED) {
                        // 歌詞が現在の曲のものかを確認してから表示する
                        String key = LyricsCache.keyOf(s.title, s.artist);
                        if (key.equals(LyricsManager.getCurrentKey())) {
                            lyricLine = LyricsManager.currentLineText(s.positionMs);
                            if (overlay) {
                                nextLine = LyricsManager.nextLineText(s.positionMs);
                            }
                        }
                    }
                    v.setTextViewText(R.id.tv_lyrics,
                            (lyricLine != null && !lyricLine.isEmpty())
                                    ? "♪ " + lyricLine : "");
                    v.setViewVisibility(R.id.tv_lyrics, android.view.View.VISIBLE);
                    if (overlay) {
                        // 2行目: 次の行 (無ければ空のまま高さだけ確保)
                        v.setTextViewText(R.id.tv_lyrics_next,
                                (nextLine != null && !nextLine.isEmpty()) ? nextLine : "");
                        v.setViewVisibility(R.id.tv_lyrics_next, android.view.View.VISIBLE);
                    }
                } else {
                    v.setTextViewText(R.id.tv_lyrics, "");
                    v.setViewVisibility(R.id.tv_lyrics, android.view.View.GONE);
                    if (overlay) {
                        v.setTextViewText(R.id.tv_lyrics_next, "");
                        v.setViewVisibility(R.id.tv_lyrics_next, android.view.View.GONE);
                    }
                }
            }
            int btnColor = Color.WHITE;
            v.setTextColor(R.id.btn_play, btnColor);
            v.setTextViewText(R.id.btn_play, s.isPlaying() ? "⏸" : "▶");
            if (wide) {
                v.setTextColor(R.id.btn_prev, btnColor);
                v.setTextColor(R.id.btn_next, btnColor);
            } else {
                v.setTextColor(R.id.btn_next, btnColor);
            }
        } else {
            // セッションが無い時。既定アプリが指定されていれば
            // 再生ボタンで「起動して再生」できることを案内し、ボタンを有効見た目にする
            String defPkg = MusicSettings.getDefaultPkg(ctx);
            boolean canLaunch = !defPkg.isEmpty();
            String defLabel = canLaunch ? MediaHub.labelFor(ctx, defPkg) : "";
            int disabled = Color.parseColor("#6E6191");
            if (wide) {
                v.setTextViewText(R.id.tv_title, "再生中の曲がありません");
                v.setTextViewText(R.id.tv_artist, canLaunch
                        ? "▶で " + defLabel + " を起動して再生"
                        : "Spotify等で再生を始めてください");
                v.setTextViewText(R.id.tv_source, "");
                v.setTextViewText(R.id.tv_lyrics, "");
                v.setViewVisibility(R.id.tv_lyrics, android.view.View.GONE);
                if (overlay) {
                    v.setTextViewText(R.id.tv_lyrics_next, "");
                    v.setViewVisibility(R.id.tv_lyrics_next, android.view.View.GONE);
                }
                v.setTextColor(R.id.btn_play, canLaunch ? Color.WHITE : disabled);
                v.setTextViewText(R.id.btn_play, "▶");
                v.setTextColor(R.id.btn_prev, disabled);
                v.setTextColor(R.id.btn_next, disabled);
            } else {
                v.setTextViewText(R.id.tv_title, canLaunch
                        ? "▶で " + defLabel + " を起動して再生"
                        : "再生中の曲がありません");
                v.setTextColor(R.id.btn_play, canLaunch ? Color.WHITE : disabled);
                v.setTextViewText(R.id.btn_play, "▶");
                v.setTextColor(R.id.btn_next, disabled);
            }
        }

        // 操作ボタン
        v.setOnClickPendingIntent(R.id.btn_play, controlIntent(ctx, ControlReceiver.ACTION_PLAY_PAUSE, 1));
        v.setOnClickPendingIntent(R.id.btn_next, controlIntent(ctx, ControlReceiver.ACTION_NEXT, 2));
        if (wide) {
            v.setOnClickPendingIntent(R.id.btn_prev, controlIntent(ctx, ControlReceiver.ACTION_PREV, 3));
        }
        return v;
    }

    private static PendingIntent controlIntent(Context ctx, String action, int requestCode) {
        Intent i = new Intent(ctx, ControlReceiver.class).setAction(action);
        return PendingIntent.getBroadcast(ctx, requestCode, i, pendingFlags());
    }

    private static int pendingFlags() {
        return PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
    }
}
