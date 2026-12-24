package com.wellvil.musicdeckwidget;

import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.Context;

/** 全サイズ共通の AppWidgetProvider 基底クラス。描画は MusicUpdater に委譲する。 */
public abstract class BaseMusicWidgetProvider extends AppWidgetProvider {

    @Override
    public void onUpdate(Context context, AppWidgetManager appWidgetManager, int[] appWidgetIds) {
        // 配置直後は現在のセッション状態で描く (定期更新は使わず、変化はセッションコールバックで受ける)
        MediaHub.attach(context);
        MusicUpdater.updateAll(context);
    }

    @Override
    public void onEnabled(Context context) {
        MediaHub.attach(context);
    }
}
