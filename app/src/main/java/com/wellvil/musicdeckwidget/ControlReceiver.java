package com.wellvil.musicdeckwidget;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** ウィジェットの操作ボタン (⏮ ▶/⏸ ⏭) を受けて MediaHub へ渡す。 */
public class ControlReceiver extends BroadcastReceiver {

    public static final String ACTION_PLAY_PAUSE = "com.wellvil.musicdeckwidget.ACTION_PLAY_PAUSE";
    public static final String ACTION_NEXT = "com.wellvil.musicdeckwidget.ACTION_NEXT";
    public static final String ACTION_PREV = "com.wellvil.musicdeckwidget.ACTION_PREV";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        // プロセスが再起動されていた場合に備えて接続を試みてから操作する
        MediaHub.attach(context);
        switch (intent.getAction()) {
            case ACTION_PLAY_PAUSE:
                MediaHub.playPause();
                break;
            case ACTION_NEXT:
                MediaHub.next();
                break;
            case ACTION_PREV:
                MediaHub.prev();
                break;
            default:
                break;
        }
    }
}
