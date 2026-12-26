package com.wellvil.musicdeckwidget;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;

/**
 * ウィジェットの再生ボタン (セッションが無い時) の遷移先 (v0.4.8)。
 *
 * セッションが無い時、ウィジェットの再生ボタンは「対象アプリを直接開く」
 * ボタンになる。ただし PendingIntent を対象アプリの起動インテントへ
 * 直接向けると、タップしても自アプリのコードは一切走らず、「再開したい」
 * という意思表示をマーカーに残せない。そこで遷移先をこの不可視の
 * 中継 Activity にしてある (getActivity の遷移先の工夫):
 *
 * - ウィジェットホスト (ランチャー) が PendingIntent を送るため、
 *   この Activity はユーザーのタップを起点にフォアグラウンドで起動する
 *   (バックグラウンド起動制限を受けない)。
 * - 起動直後に再開マーカー (pending フラグ + openResumePending) を立てる。
 *   マーカーは描画時点ではなくタップの後に立つので、「ボタンが直接起動に
 *   なっていた」ことと「実際にタップされた」ことを取り違えない。
 * - そのまま v0.4.7 のフォアグラウンド経路
 *   (LaunchPlayHelper.startSequenceFromForeground) で対象アプリを起動し、
 *   セッションが現れて再生が実際に始まるまで監視する (v0.4.9 の
 *   再生確認型シーケンス、上限は約60秒)。セッション出現を
 *   MediaHub 側で推測して再生する仕組みは既存には無く (見張り役は既存
 *   セッションの一時停止検知のみ)、推測ベースにするとアプリドロワーから
 *   手動で開いた場合との区別もつかないため、この中継方式を選んだ。
 * - 画面は半透明テーマ + タッチ・フォーカスを一切受けないフラグで、
 *   見た目にも操作にも干渉しない。シーケンス終了 (onDone) で閉じる。
 *   先に閉じられた場合の起動失敗は LaunchPlayHelper 側で例外として
 *   記録される (v0.4.7 の想定どおり)。
 */
public class WidgetLaunchActivity extends Activity {

    /** 起動して再生させたい対象アプリのパッケージ名を渡す Extra。 */
    public static final String EXTRA_TARGET_PKG = "target_pkg";

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 不可視のまま素通りさせる: タッチもキー入力も受け取らない
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);

        String pkg = getIntent() != null
                ? getIntent().getStringExtra(EXTRA_TARGET_PKG) : null;
        // 遷移先は自アプリの PendingIntent だけだが、念のため対象として
        // 正当なパッケージ (対象リスト内 or 既定アプリ) かつ起動可能な
        // 場合だけ進める。それ以外は何もせず閉じる。
        if (pkg == null || pkg.isEmpty()
                || (!MusicSettings.isTargetPkg(this, pkg)
                        && !pkg.equals(MusicSettings.getDefaultPkg(this)))
                || !LaunchPlayHelper.isLaunchable(this, pkg)) {
            finish();
            return;
        }

        // タップ = 「再開したい」という意思表示。ここで初めてマーカーを立てる
        // (BootReceiver が起動時に立てるのと同じ2つ)。
        MusicSettings.setPendingResume(this);
        MusicSettings.setOpenResumePending(this);

        // フォアグラウンドから「起動 → セッションを待つ → 再生 → 再生確認」を
        // 実行する。確認ロジックは自動再開と同じ再生確認型で、上限は約60秒
        // (中継 Activity を約3分も残さないための短縮。v0.4.9)。
        // 保険通知は出さない (ユーザーが目の前で操作しているため)。
        LaunchPlayHelper.startSequenceFromForeground(this, pkg, false,
                () -> mainHandler.post(() -> {
                    if (!isFinishing() && !isDestroyed()) finish();
                }),
                LaunchPlayHelper.CONFIRM_TIMEOUT_WIDGET_MS,
                ResumeLog.beginAttempt(this, ResumeLog.ROUTE_WIDGET));
    }
}
