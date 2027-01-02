package com.wellvil.musicdeckwidget;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * MusicDeck Widgetのアプリ画面。
 * 大きなジャケットと曲情報、シークバー、操作ボタン、通知アクセスの案内を表示する。
 */
public class MainActivity extends Activity implements MediaHub.UiListener, LyricsManager.Listener {

    /** 「タップで音楽を再開」通知から起動されたことを示す extra。 */
    public static final String EXTRA_AUTO_RESUME = "extra_auto_resume";

    /** 再開ログのファイル保存 (保存先選択) のリクエストコード (v0.5.8)。 */
    private static final int REQ_EXPORT_RESUME_LOG = 1007;

    private TextView tvPermStatus;
    private Button btnPerm;
    private RadioGroup rgDefaultApp;
    private RadioButton rbNone;
    private RadioButton rbSpotify;
    private RadioButton rbAmazon;
    private RadioButton rbYtMusic;
    private Switch swBootResume;
    private Switch swInterruptResume;
    private Switch swOtherApps;
    private Switch swLyrics;
    private android.widget.RadioGroup rgWideLayout;
    private TextView tvBgValue;
    private SeekBar sbBg;
    private Button btnLyricsOffsetMinus;
    private Button btnLyricsOffsetPlus;
    private TextView tvLyricsOffsetValue;
    private TextView tvResumeNotifStatus;
    private TextView tvResumeLog;
    private TextView tvVersion;
    private TextView tvUpdateStatus;
    private TextView tvUpdateUrl;
    private Button btnCheckUpdate;
    private Button btnOpenRelease;
    private View layoutLyricsSection;
    private TextView tvLyricsStatus;
    private android.widget.ScrollView scrollLyrics;
    private android.widget.LinearLayout layoutLyricsLines;
    private final java.util.List<TextView> lineViews = new java.util.ArrayList<>();
    private String builtLyricsKey = "";
    private int builtLyricsState = -1;
    private int lastHighlightIndex = -2;
    private ImageView imgArt;
    private TextView tvSource;
    private TextView tvTitle;
    private TextView tvArtist;
    private TextView tvAlbum;
    private SeekBar seek;
    private TextView tvPos;
    private TextView tvDur;
    private Button btnPlay;
    private Button btnOpenApp;

    private final Handler ticker = new Handler(Looper.getMainLooper());
    private boolean userSeeking = false;
    private String currentSourcePkg = "";
    /** アプリを開いた時の自動再開 (v0.3.3) をこの画面インスタンスで確認済みか。
     *  実際の1回限りの制御は保留マーカーの消費が担い、これは onResume の
     *  再入 (設定画面から戻る等) で判定自体を繰り返さないための補助。 */
    private boolean openResumeChecked = false;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refreshPlaybackPosition();
            updateLyricsHighlight(false);
            ticker.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        tvPermStatus = findViewById(R.id.tv_perm_status);
        btnPerm = findViewById(R.id.btn_perm);
        rgDefaultApp = findViewById(R.id.rg_default_app);
        rbNone = findViewById(R.id.rb_none);
        rbSpotify = findViewById(R.id.rb_spotify);
        rbAmazon = findViewById(R.id.rb_amazon);
        rbYtMusic = findViewById(R.id.rb_ytmusic);
        swBootResume = findViewById(R.id.sw_boot_resume);
        swInterruptResume = findViewById(R.id.sw_interrupt_resume);
        swOtherApps = findViewById(R.id.sw_other_apps);
        swLyrics = findViewById(R.id.sw_lyrics);
        rgWideLayout = findViewById(R.id.rg_wide_layout);
        tvBgValue = findViewById(R.id.tv_bg_value);
        sbBg = findViewById(R.id.sb_bg);
        btnLyricsOffsetMinus = findViewById(R.id.btn_lyrics_offset_minus);
        btnLyricsOffsetPlus = findViewById(R.id.btn_lyrics_offset_plus);
        tvLyricsOffsetValue = findViewById(R.id.tv_lyrics_offset_value);
        tvResumeNotifStatus = findViewById(R.id.tv_resume_notif_status);
        tvResumeLog = findViewById(R.id.tv_resume_log);
        findViewById(R.id.btn_clear_resume_log).setOnClickListener(v -> {
            ResumeLog.clear(this);
            refreshResumeLog();
        });
        findViewById(R.id.btn_export_resume_log).setOnClickListener(v -> exportResumeLog());
        tvVersion = findViewById(R.id.tv_version);
        setupVersionLabel();
        setupUpdateUi();
        UpdateChecker.maybeCheckAsync(this);
        layoutLyricsSection = findViewById(R.id.layout_lyrics_section);
        tvLyricsStatus = findViewById(R.id.tv_lyrics_status);
        scrollLyrics = findViewById(R.id.scroll_lyrics);
        layoutLyricsLines = findViewById(R.id.layout_lyrics_lines);
        setupSettings();

        // 起動時再開の保険通知を出すために通知許可を求める (未許可でも本体は動く)
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            try {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1001);
            } catch (RuntimeException ignored) {
            }
        }
        handleAutoResumeIntent(getIntent());
        imgArt = findViewById(R.id.img_art);
        tvSource = findViewById(R.id.tv_source);
        tvTitle = findViewById(R.id.tv_title);
        tvArtist = findViewById(R.id.tv_artist);
        tvAlbum = findViewById(R.id.tv_album);
        seek = findViewById(R.id.seek);
        tvPos = findViewById(R.id.tv_pos);
        tvDur = findViewById(R.id.tv_dur);
        btnPlay = findViewById(R.id.btn_play);
        btnOpenApp = findViewById(R.id.btn_open_app);

        btnPerm.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
            } catch (RuntimeException ignored) {
            }
        });

        btnPlay.setOnClickListener(v -> MediaHub.playPause());
        findViewById(R.id.btn_next).setOnClickListener(v -> MediaHub.next());
        findViewById(R.id.btn_prev).setOnClickListener(v -> MediaHub.prev());

        btnOpenApp.setOnClickListener(v -> {
            if (currentSourcePkg == null || currentSourcePkg.isEmpty()) return;
            try {
                Intent launch = getPackageManager().getLaunchIntentForPackage(currentSourcePkg);
                if (launch != null) startActivity(launch);
            } catch (RuntimeException ignored) {
            }
        });

        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (fromUser) tvPos.setText(formatTime(progress));
            }

            @Override
            public void onStartTrackingTouch(SeekBar sb) {
                userSeeking = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                userSeeking = false;
                MediaHub.seekTo(sb.getProgress());
            }
        });

        MediaHub.addUiListener(this);
        LyricsManager.addListener(this);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleAutoResumeIntent(intent);
    }

    /** 通知タップ等から自動再開つきで起動された場合に、画面側から再開シーケンスを実行する。 */
    private void handleAutoResumeIntent(Intent intent) {
        if (intent == null) return;
        if (!intent.getBooleanExtra(EXTRA_AUTO_RESUME, false)) return;
        intent.removeExtra(EXTRA_AUTO_RESUME);
        // 通知タップの経路で再開を担うので、アプリを開いた時の再開マーカーは
        // ここで片付ける (続く onResume で二重に試行しないため、v0.3.3)
        MusicSettings.clearOpenResumePending(this);
        // 再開候補 (v0.3.6 の救済込み) があればそちらを優先し、
        // 無ければ従来どおり保存された再生元アプリを使う
        String candidate = MusicSettings.resumeCandidatePkg(this);
        String target = candidate != null ? candidate : MusicSettings.getLastPkg(this);
        if (!MusicSettings.isTargetPkg(this, target)
                || !LaunchPlayHelper.isLaunchable(this, target)) {
            target = MusicSettings.getDefaultPkg(this);
        }
        if (target != null && !target.isEmpty()) {
            // 通知タップ経路も起動時自動再開の試行として診断ログに残す (v0.3.2)。
            // v0.4.7: 画面が前面にあるので、対象アプリの起動には Activity の
            // Context を使うフォアグラウンド経路で実行する (アプリケーション
            // Context 経由だとバックグラウンド起動とみなされる恐れがある)。
            LaunchPlayHelper.startSequenceFromForeground(this, target, false, null,
                    LaunchPlayHelper.CONFIRM_TIMEOUT_MS,
                    ResumeLog.beginAttempt(this, ResumeLog.ROUTE_NOTIFICATION));
        }
    }

    /** 設定セクション (既定アプリ選択・自動再開トグル) の初期化。変更は即時保存される。 */
    private void setupSettings() {
        setupAppRadio(rbSpotify, MusicSettings.PKG_SPOTIFY, "Spotify");
        setupAppRadio(rbAmazon, MusicSettings.PKG_AMAZON, "Amazon Music");
        setupAppRadio(rbYtMusic, MusicSettings.PKG_YT_MUSIC, "YouTube Music");

        String current = MusicSettings.getDefaultPkg(this);
        int checkId = R.id.rb_none;
        if (MusicSettings.PKG_SPOTIFY.equals(current) && rbSpotify.isEnabled()) {
            checkId = R.id.rb_spotify;
        } else if (MusicSettings.PKG_AMAZON.equals(current) && rbAmazon.isEnabled()) {
            checkId = R.id.rb_amazon;
        } else if (MusicSettings.PKG_YT_MUSIC.equals(current) && rbYtMusic.isEnabled()) {
            checkId = R.id.rb_ytmusic;
        }
        rgDefaultApp.check(checkId);

        rgDefaultApp.setOnCheckedChangeListener((group, checkedId) -> {
            String pkg = MusicSettings.PKG_NONE;
            if (checkedId == R.id.rb_spotify) pkg = MusicSettings.PKG_SPOTIFY;
            else if (checkedId == R.id.rb_amazon) pkg = MusicSettings.PKG_AMAZON;
            else if (checkedId == R.id.rb_ytmusic) pkg = MusicSettings.PKG_YT_MUSIC;
            MusicSettings.setDefaultPkg(this, pkg);
            MusicUpdater.updateAll(this);
        });

        swBootResume.setChecked(MusicSettings.isBootResumeEnabled(this));
        swBootResume.setOnCheckedChangeListener((buttonView, isChecked) ->
                MusicSettings.setBootResumeEnabled(this, isChecked));
        swInterruptResume.setChecked(MusicSettings.isInterruptResumeEnabled(this));
        swInterruptResume.setOnCheckedChangeListener((buttonView, isChecked) ->
                MusicSettings.setInterruptResumeEnabled(this, isChecked));
        swOtherApps.setChecked(MusicSettings.isIncludeOtherAppsEnabled(this));
        swOtherApps.setOnCheckedChangeListener((buttonView, isChecked) -> {
            MusicSettings.setIncludeOtherAppsEnabled(this, isChecked);
            // 対象範囲が変わるのでセッションを選び直して即反映する
            MediaHub.refreshSessions(this);
            MusicUpdater.updateAll(this);
        });
        swLyrics.setChecked(MusicSettings.isLyricsEnabled(this));
        swLyrics.setOnCheckedChangeListener((buttonView, isChecked) -> {
            MusicSettings.setLyricsEnabled(this, isChecked);
            LyricsManager.onSettingsChanged(this);
            refreshLyrics();
        });
        // ワイド表示のパターン (v0.4.1): レイアウト自体が変わるので即再描画する
        rgWideLayout.check(MusicSettings.getWideLayout(this) == 1
                ? R.id.rb_wide_overlay : R.id.rb_wide_std);
        rgWideLayout.setOnCheckedChangeListener((group, checkedId) -> {
            MusicSettings.setWideLayout(this, checkedId == R.id.rb_wide_overlay ? 1 : 0);
            MusicUpdater.updateAll(this);
        });

        // 背景の不透明度 (v0.4.4): ドラッグ中はラベルだけ更新し、
        // 離した時に保存＋全ウィジェット再描画する (WeatherDeck と同じ操作感)
        int bgPct = MusicSettings.getBgAlphaPct(this);
        sbBg.setProgress(bgPct);
        tvBgValue.setText("背景の不透明度: " + bgPct + "%");
        sbBg.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                tvBgValue.setText("背景の不透明度: " + progress + "%");
            }

            @Override
            public void onStartTrackingTouch(SeekBar sb) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                MusicSettings.setBgAlphaPct(MainActivity.this, sb.getProgress());
                MusicUpdater.updateAll(MainActivity.this);
            }
        });

        // 歌詞のタイミング調整 (v0.3.2): −/+ で 0.5秒ずつ、-5.0〜+5.0秒
        LyricsManager.refreshOffset(this);
        refreshLyricsOffsetUi();
        btnLyricsOffsetMinus.setOnClickListener(v -> adjustLyricsOffset(-MusicSettings.LYRICS_OFFSET_STEP_MS));
        btnLyricsOffsetPlus.setOnClickListener(v -> adjustLyricsOffset(MusicSettings.LYRICS_OFFSET_STEP_MS));
    }

    /**
     * 設定エリア末尾のバージョン表示 (v0.3.5)。
     * 版数はハードコードせず、実行時に PackageManager から versionName を
     * 取得して「MusicDeck Widget vX.Y.Z」の形で表示する。
     * 取得に失敗した場合は表示自体を省略する (GONE)。
     */
    private void setupVersionLabel() {
        if (tvVersion == null) return;
        try {
            String versionName = getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName;
            if (versionName == null || versionName.isEmpty()) {
                tvVersion.setVisibility(View.GONE);
                return;
            }
            tvVersion.setText(getString(R.string.app_name) + " v" + versionName);
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            tvVersion.setVisibility(View.GONE);
        }
    }

    // ---------- アップデート確認 (v0.5.5、WeatherDeck v0.5.1 の試作を展開。v0.5.6 で失敗表示と照会方式を修正) ----------

    private void setupUpdateUi() {
        tvUpdateStatus = findViewById(R.id.tv_update_status);
        tvUpdateUrl = findViewById(R.id.tv_update_url);
        btnCheckUpdate = findViewById(R.id.btn_check_update);
        btnOpenRelease = findViewById(R.id.btn_open_release);
        if (btnCheckUpdate != null) {
            btnCheckUpdate.setOnClickListener(v -> {
                btnCheckUpdate.setEnabled(false);
                btnCheckUpdate.setText("確認中…");
                UpdateChecker.checkNowAsync(this, () -> runOnUiThread(() -> {
                    btnCheckUpdate.setEnabled(true);
                    btnCheckUpdate.setText("アップデートを確認");
                    refreshUpdateUi();
                    // v0.5.6: 照会に失敗した時は「最新の状態です」と誤表示しない
                    String msg;
                    if (UpdateChecker.lastResult(this) == UpdateChecker.RESULT_FAIL) {
                        msg = "確認できませんでした（通信エラー）。時間をおいて再度お試しください";
                    } else if (UpdateChecker.hasUpdate(this)) {
                        msg = "新しいバージョン v" + UpdateChecker.latestVersion(this) + " があります";
                    } else {
                        msg = "確認しました（最新の状態です）";
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                }));
            });
        }
        if (btnOpenRelease != null) {
            btnOpenRelease.setOnClickListener(v -> {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW,
                            Uri.parse(UpdateChecker.latestUrl(this))));
                } catch (Exception e) {
                    Toast.makeText(this, "開けるブラウザがありません。下に表示のアドレスを使ってください",
                            Toast.LENGTH_LONG).show();
                }
            });
        }
        refreshUpdateUi();
    }

    private void refreshUpdateUi() {
        if (tvUpdateStatus == null) return;
        String cur = UpdateChecker.currentVersion(this);
        if (UpdateChecker.lastResult(this) == UpdateChecker.RESULT_FAIL) {
            // v0.5.6: 直近の照会が失敗なら、失敗と理由が分かる表示にする
            long at = UpdateChecker.lastFailAt(this) > 0
                    ? UpdateChecker.lastFailAt(this) : UpdateChecker.lastCheckAt(this);
            String when = new java.text.SimpleDateFormat("M/d HH:mm", java.util.Locale.JAPAN)
                    .format(new java.util.Date(at));
            int code = UpdateChecker.lastHttpCode(this);
            tvUpdateStatus.setText("アップデート: 確認できませんでした（" + when + "、"
                    + (code > 0 ? "HTTP " + code : "通信エラー")
                    + "）。時間をおいて「アップデートを確認」を押してください。");
            tvUpdateStatus.setTextColor(0xFFFFFFFF);
        } else if (UpdateChecker.hasUpdate(this)) {
            tvUpdateStatus.setText("新しいバージョン v" + UpdateChecker.latestVersion(this)
                    + " があります（現在の版は v" + cur + "）");
            tvUpdateStatus.setTextColor(0xFFFFC107);
        } else if (UpdateChecker.lastCheckAt(this) > 0) {
            String when = new java.text.SimpleDateFormat("M/d HH:mm", java.util.Locale.JAPAN)
                    .format(new java.util.Date(UpdateChecker.lastCheckAt(this)));
            tvUpdateStatus.setText("アップデート: 最新版です（v" + cur + "、" + when + " 確認）");
            tvUpdateStatus.setTextColor(0xFFFFFFFF);
        } else {
            tvUpdateStatus.setText("アップデート: まだ確認していません");
            tvUpdateStatus.setTextColor(0xFFFFFFFF);
        }
        if (tvUpdateUrl != null) tvUpdateUrl.setText(UpdateChecker.latestUrl(this));
    }

    /** タイミング調整の現在値表示と、範囲端でのボタン有効/無効を更新する。 */
    private void refreshLyricsOffsetUi() {
        int ms = MusicSettings.getLyricsOffsetMs(this);
        tvLyricsOffsetValue.setText(formatOffsetMs(ms));
        btnLyricsOffsetMinus.setEnabled(ms > MusicSettings.LYRICS_OFFSET_MIN_MS);
        btnLyricsOffsetPlus.setEnabled(ms < MusicSettings.LYRICS_OFFSET_MAX_MS);
    }

    /** タイミング調整を変更し、アプリ画面とウィジェットの両方へ即反映する。 */
    private void adjustLyricsOffset(int deltaMs) {
        int ms = MusicSettings.clampLyricsOffset(
                MusicSettings.getLyricsOffsetMs(this) + deltaMs);
        MusicSettings.setLyricsOffsetMs(this, ms);
        LyricsManager.refreshOffset(this);
        refreshLyricsOffsetUi();
        lastHighlightIndex = -2; // ハイライトを強制的に付け直す
        updateLyricsHighlight(true);
        MusicUpdater.updateAll(this);
    }

    private static String formatOffsetMs(int ms) {
        String sign = ms > 0 ? "+" : (ms < 0 ? "-" : "");
        return sign + String.format(java.util.Locale.US, "%.1f秒", Math.abs(ms) / 1000.0f);
    }

    /** 候補アプリのラジオボタンに、インストール状態を反映する。 */
    private void setupAppRadio(RadioButton rb, String pkg, String label) {
        boolean installed = LaunchPlayHelper.isLaunchable(this, pkg);
        rb.setText(installed ? label : label + "（未インストール）");
        rb.setEnabled(installed);
    }

    @Override
    protected void onDestroy() {
        MediaHub.removeUiListener(this);
        LyricsManager.removeListener(this);
        super.onDestroy();
    }

    @Override
    protected void onResume() {
        super.onResume();
        MediaHub.attach(this);
        tryOpenResume();
        refreshPermission();
        refreshUi();
        refreshUpdateUi();
        ticker.removeCallbacks(tick);
        ticker.post(tick);
    }

    /**
     * アプリを開いた時の自動再開 (v0.3.3、本命の対策)。
     *
     * 背景: Nothing Phone (Android 14系) の再開ログで、起動直後の裏側からの
     * 再開 (BootReceiver / リスナー接続時) は、アプリ起動を試みても相手アプリの
     * セッションが立ち上がらず失敗することが確定した (バックグラウンド起動制限)。
     * 一方、利用者の操作を起点にした起動→再生 (ウィジェットの再生ボタン) は
     * 実機で成功している。そこで、裏側で届かなかった再開の保留が残っていれば、
     * ユーザーがこのアプリを開いたタイミングで、フォアグラウンドから
     * もう一度だけ再開シーケンスを実行する。ウィジェット本体タップで
     * この画面が開く経路でも同じく効く。
     *
     * 発動条件 (すべて満たす時だけ):
     * - 「起動時に音楽を自動再開」が ON
     * - BootReceiver が立てた保留マーカーが残っている
     *   (リスナー接続時の保留フラグとは別管理。そちらの試行が失敗しても残る)
     * - 保存状態が「再生中」で保存から12時間以内
     * - 対象セッションが既に再生中でない (鳴っている音楽の邪魔をしない)
     *
     * 多重実行の防止:
     * - マーカーは実行前に消費 (クリア) するので、onResume の再入や
     *   画面の再表示で二重には走らない。画面が作り直されても同じ。
     * - LaunchPlayHelper 側の同時実行ガードも従来どおり効く。
     * - この画面インスタンス内では openResumeChecked で判定を1回に絞る。
     */
    private void tryOpenResume() {
        if (openResumeChecked) return;
        openResumeChecked = true;
        if (!MusicSettings.isBootResumeEnabled(this)) return;
        if (!MusicSettings.hasOpenResumePending(this)) return;
        // 再開候補の判定は v0.3.6 から resumeCandidatePkg に一本化
        // (起動直後の上書き救済を含む)
        final String candidate = MusicSettings.resumeCandidatePkg(this);
        if (candidate == null) {
            // 再生中で終わっていなかった等、再開すべき状態でなければ
            // マーカーだけ片付けて終わる
            MusicSettings.clearOpenResumePending(this);
            return;
        }
        if (MediaHub.anyTargetSessionPlaying(this, null)) {
            // 既に対象の音楽が鳴っている (裏側の再開が届いた、または
            // ユーザーが自分で再生を始めた) なら何もしない
            MusicSettings.clearOpenResumePending(this);
            return;
        }
        // 再開先の決定規則は BootReceiver と同じ:
        // 再開候補のアプリ。対象外・起動できない場合は既定アプリへ。
        String target = candidate;
        if (!MusicSettings.isTargetPkg(this, target)
                || !LaunchPlayHelper.isLaunchable(this, target)) {
            target = MusicSettings.getDefaultPkg(this);
        }
        // 実行前に消費する (判定の再入で二重に走らせない)
        MusicSettings.clearOpenResumePending(this);
        if (target == null || target.isEmpty()) {
            ResumeLog.recordSkip(this, ResumeLog.ROUTE_APP_OPEN, "",
                    "再開先のアプリが決まらなかった");
            return;
        }
        // v0.4.9: 裏側の試行と同じ「再生確認型」シーケンス (監視上限は
        // 約180秒) で実行する。監視は専用スレッドで回るため画面は
        // ブロックされず、ユーザーはそのまま画面の操作を続けられる。
        // 失敗しても保険通知は出し直さない (ユーザーが目の前にいるので、
        // そのまま画面の再生ボタンで続けられる。保険通知は裏側の試行で
        // 既に出ている)。
        // v0.4.7: 対象アプリの起動は Activity の Context から行う
        // フォアグラウンド経路を使うことを明示する。以前は startSequence が
        // 内部でアプリケーション Context に置き換えていたため、画面が前面に
        // あってもバックグラウンド起動扱いで無言で破棄される恐れがあった。
        // 起動試行は ROUTE_APP_OPEN の Attempt として再開ログに残る。
        LaunchPlayHelper.startSequenceFromForeground(this, target, false, null,
                LaunchPlayHelper.CONFIRM_TIMEOUT_MS,
                ResumeLog.beginAttempt(this, ResumeLog.ROUTE_APP_OPEN));
    }

    @Override
    protected void onPause() {
        ticker.removeCallbacks(tick);
        super.onPause();
    }

    @Override
    public void onMediaChanged() {
        runOnUiThread(this::refreshUi);
    }

    @Override
    public void onLyricsChanged() {
        runOnUiThread(this::refreshLyrics);
    }

    private void refreshPermission() {
        boolean granted = MediaHub.hasNotificationAccess(this);
        tvPermStatus.setText(granted
                ? "通知アクセス: 許可済み ✓"
                : "通知アクセス: 未許可 (再生情報を受け取るために必要です)");
        btnPerm.setVisibility(granted ? View.GONE : View.VISIBLE);
    }

    private void refreshUi() {
        MediaHub.Snapshot s = MediaHub.snapshot(this);
        currentSourcePkg = s.sourcePkg;

        Bitmap art = MediaHub.shrink(s.art, 512);
        if (art != null) {
            imgArt.setImageBitmap(art);
        } else {
            imgArt.setImageResource(R.drawable.ic_art_placeholder);
        }

        if (s.hasSession) {
            tvTitle.setText(s.title.isEmpty() ? "(曲名なし)" : s.title);
            tvArtist.setText(s.artist.isEmpty()
                    ? "Spotify や Amazon Music で再生を始めてください" : s.artist);
            tvAlbum.setText(s.album);
            tvSource.setText(s.sourceLabel.isEmpty() ? "" : "再生元: " + s.sourceLabel);
            btnPlay.setText(s.isPlaying() ? "⏸" : "▶");
            btnOpenApp.setEnabled(!s.sourcePkg.isEmpty());
            btnOpenApp.setText(s.sourceLabel.isEmpty()
                    ? "再生元アプリを開く" : s.sourceLabel + " を開く");
        } else {
            tvTitle.setText("再生中の曲がありません");
            String defPkg = MusicSettings.getDefaultPkg(this);
            if (!defPkg.isEmpty()) {
                tvArtist.setText("▶ボタンで " + MediaHub.labelFor(this, defPkg) + " を起動して再生します");
            } else {
                tvArtist.setText("Spotify や Amazon Music で再生を始めてください");
            }
            tvAlbum.setText("");
            tvSource.setText("");
            btnPlay.setText("▶");
            btnOpenApp.setEnabled(false);
            btnOpenApp.setText("再生元アプリを開く");
        }
        refreshPlaybackPosition();
        refreshLyrics();
        refreshResumeLog();
    }

    /** 再開ログ (起動時自動再開の診断記録) と保険通知の許可状態を表示する (v0.3.2)。 */
    private void refreshResumeLog() {
        if (tvResumeLog == null) return;
        boolean permitted = ResumeNotifier.isPermissionGranted(this);
        tvResumeNotifStatus.setText(permitted
                ? "保険通知（タップで音楽を再開）の許可: 許可済み"
                : "保険通知（タップで音楽を再開）の許可: 未許可（再開に失敗しても通知は出ません）");
        tvResumeLog.setText(ResumeLog.formatForDisplay(this));
    }

    /** 再開ログをテキストファイルに保存する (v0.5.8)。保存先は利用者が選ぶ。 */
    private void exportResumeLog() {
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.JAPAN).format(new Date());
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_TITLE, "MusicDeck_resume_log_" + stamp + ".txt");
        try {
            startActivityForResult(intent, REQ_EXPORT_RESUME_LOG);
        } catch (RuntimeException e) {
            Toast.makeText(this, "保存先を選ぶ画面を開けませんでした", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_EXPORT_RESUME_LOG || resultCode != RESULT_OK
                || data == null || data.getData() == null) {
            return;
        }
        Uri uri = data.getData();
        String text = ResumeLog.formatForExport(this);
        new Thread(() -> {
            boolean ok = false;
            try (OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
                if (out != null) {
                    out.write(text.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    ok = true;
                }
            } catch (Exception ignored) {
            }
            boolean done = ok;
            runOnUiThread(() -> Toast.makeText(this,
                    done ? "再開ログを保存しました" : "再開ログの保存に失敗しました",
                    Toast.LENGTH_LONG).show());
        }).start();
    }

    // ---- 歌詞表示 (v0.3.0) ----

    /** 歌詞エリア全体を現在の歌詞状態に合わせて描き直す (行の再構築は状態が変わった時だけ)。 */
    private void refreshLyrics() {
        if (layoutLyricsSection == null) return;
        if (!MusicSettings.isLyricsEnabled(this)) {
            layoutLyricsSection.setVisibility(View.GONE);
            return;
        }
        layoutLyricsSection.setVisibility(View.VISIBLE);
        int state = LyricsManager.getState();
        String key = LyricsManager.getCurrentKey();
        switch (state) {
            case LyricsManager.STATE_LOADING:
                tvLyricsStatus.setText("歌詞を取得中…");
                break;
            case LyricsManager.STATE_NOT_FOUND:
                tvLyricsStatus.setText("歌詞が見つかりませんでした");
                break;
            case LyricsManager.STATE_ERROR:
                tvLyricsStatus.setText("歌詞を取得できませんでした（通信エラー）");
                break;
            case LyricsManager.STATE_PLAIN:
                tvLyricsStatus.setText("同期歌詞はありません（全文表示）");
                break;
            case LyricsManager.STATE_SYNCED:
                tvLyricsStatus.setText("");
                break;
            default:
                tvLyricsStatus.setText("");
                break;
        }
        if (state == builtLyricsState && key.equals(builtLyricsKey)) {
            updateLyricsHighlight(true);
            return;
        }
        builtLyricsState = state;
        builtLyricsKey = key;
        lastHighlightIndex = -2;
        lineViews.clear();
        layoutLyricsLines.removeAllViews();
        if (state == LyricsManager.STATE_SYNCED) {
            java.util.List<LyricsManager.Line> lines = LyricsManager.getLines();
            for (LyricsManager.Line line : lines) {
                TextView tv = new TextView(this);
                tv.setText(line.text.isEmpty() ? "♪" : line.text);
                tv.setTextSize(14);
                tv.setTextColor(android.graphics.Color.parseColor("#9D8CC4"));
                tv.setPadding(dp(4), dp(3), dp(4), dp(3));
                final long seekMs = line.timeMs;
                tv.setOnClickListener(v -> MediaHub.seekTo(seekMs));
                layoutLyricsLines.addView(tv);
                lineViews.add(tv);
            }
            updateLyricsHighlight(true);
        } else if (state == LyricsManager.STATE_PLAIN) {
            TextView tv = new TextView(this);
            tv.setText(LyricsManager.getPlainText());
            tv.setTextSize(14);
            tv.setTextColor(android.graphics.Color.parseColor("#E4D9F5"));
            tv.setPadding(dp(4), dp(3), dp(4), dp(3));
            layoutLyricsLines.addView(tv);
        }
    }

    /** 同期歌詞の現在行を目立たせ、その行が中央に来るようスクロールする。 */
    private void updateLyricsHighlight(boolean force) {
        if (layoutLyricsSection == null || layoutLyricsSection.getVisibility() != View.VISIBLE) return;
        if (LyricsManager.getState() != LyricsManager.STATE_SYNCED) return;
        if (lineViews.isEmpty()) return;
        MediaHub.Snapshot s = MediaHub.snapshot(this);
        if (!s.hasSession) return;
        int idx = LyricsManager.currentLineIndex(s.positionMs);
        if (idx < 0) idx = 0; // 歌い出し前は先頭行を目立たせる
        if (!force && idx == lastHighlightIndex) return;
        lastHighlightIndex = idx;
        for (int i = 0; i < lineViews.size(); i++) {
            TextView tv = lineViews.get(i);
            if (i == idx) {
                tv.setTextColor(android.graphics.Color.WHITE);
                tv.setTextSize(16);
                tv.setTypeface(null, android.graphics.Typeface.BOLD);
            } else {
                tv.setTextColor(android.graphics.Color.parseColor("#9D8CC4"));
                tv.setTextSize(14);
                tv.setTypeface(null, android.graphics.Typeface.NORMAL);
            }
        }
        final TextView target = lineViews.get(idx);
        scrollLyrics.post(() -> {
            int y = target.getTop() - scrollLyrics.getHeight() / 2 + target.getHeight() / 2;
            scrollLyrics.smoothScrollTo(0, Math.max(0, y));
        });
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /** シークバーと時刻表示だけを更新する (1秒ごとのタイマーからも呼ばれる)。 */
    private void refreshPlaybackPosition() {
        if (userSeeking) return;
        MediaHub.Snapshot s = MediaHub.snapshot(this);
        if (s.hasSession && s.durationMs > 0) {
            seek.setMax((int) Math.min(Integer.MAX_VALUE, s.durationMs));
            seek.setProgress((int) Math.min(s.positionMs, s.durationMs));
            tvPos.setText(formatTime(s.positionMs));
            tvDur.setText(formatTime(s.durationMs));
            seek.setEnabled(true);
        } else if (s.hasSession) {
            // 長さ不明 (ライブ等) の場合は位置だけ表示しシーク不可にする
            seek.setMax(1000);
            seek.setProgress(0);
            seek.setEnabled(false);
            tvPos.setText(formatTime(s.positionMs));
            tvDur.setText("--:--");
        } else {
            seek.setMax(1000);
            seek.setProgress(0);
            seek.setEnabled(false);
            tvPos.setText("0:00");
            tvDur.setText("0:00");
        }
    }

    private static String formatTime(long ms) {
        if (ms < 0) ms = 0;
        long totalSec = ms / 1000;
        long h = totalSec / 3600;
        long m = (totalSec % 3600) / 60;
        long sec = totalSec % 60;
        if (h > 0) return String.format("%d:%02d:%02d", h, m, sec);
        return String.format("%d:%02d", m, sec);
    }
}
