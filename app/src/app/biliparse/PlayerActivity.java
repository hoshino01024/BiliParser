package app.biliparse;

import android.app.Activity;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.media.AudioFocusRequest;
import android.media.MediaPlayer;
import android.content.IntentFilter;
import android.content.BroadcastReceiver;
import android.content.Intent;
import android.media.PlaybackParams;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.HashMap;
import java.util.Map;

/**
 * 内置全屏播放器（替换旧的 196dp 小窗播放器）。
 *
 * - 比例：适应 / 铺满 / 拉伸 三档，默认按视频真实宽高比显示，不再被固定高度压变形
 * - 倍速：0.5x – 2.0x
 * - 全屏：横屏 + 沉浸式，返回键先退全屏再退出
 * - 触屏：点画面显隐控件，播放中 3.5 秒自动隐藏
 * - DASH：视频轨静音 + 音频轨单独播放，用视频轨当主时钟纠偏
 */
public class PlayerActivity extends Activity {

    public static final String EXTRA_VIDEO = "video_url";
    public static final String EXTRA_AUDIO = "audio_url";
    public static final String EXTRA_TITLE = "title";
    /** 动图（X/Twitter 的 animated_gif 是无声 mp4）：自动循环播放。 */
    public static final String EXTRA_LOOP = "loop";

    private static final int SCALE_FIT = 0;
    private static final int SCALE_CROP = 1;
    private static final int SCALE_STRETCH = 2;
    private static final String[] SCALE_LABEL = {"适应", "铺满", "拉伸"};
    private static final float[] SPEEDS = {0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f};

    private final Handler main = new Handler(Looper.getMainLooper());

    private FrameLayout root;
    private TextureView texture;
    private LinearLayout topBar;
    private LinearLayout bottomBar;
    private TextView titleView;
    private TextView centerText;
    private TextView timeText;
    private TextView playBtn;
    private TextView gearBtn;
    private SeekBar seekBar;

    /** 右下角齿轮展开的设置面板 */
    private LinearLayout settingsPanel;
    private final TextView[] speedChips = new TextView[SPEEDS.length];
    private final TextView[] scaleChips = new TextView[SCALE_LABEL.length];
    private TextView fullRow;

    private Surface surface;
    private MediaPlayer video;
    private MediaPlayer audio;
    private boolean hasAudio;
    private boolean videoReady;
    private boolean audioReady;
    private boolean started;
    private boolean playing;
    private boolean ended;
    private boolean released;
    private boolean dragging;
    private boolean fullscreen;
    private boolean controlsShown = true;
    private boolean pauseOnStart;
    /** 视频轨正在缓冲：缓冲期间视频位置停滞，不能拿它纠偏音频（否则音频反复回跳）。 */
    private boolean buffering;

    private int videoW;
    private int videoH;
    private int durationMs;
    private int scaleMode = SCALE_FIT;
    private int speedIdx = 2;

    private String videoUrl;
    private String audioUrl;
    private boolean loop;
    private int retryCount;

    // 音频焦点：来电/闹钟/其他 App 抢焦点时暂停，避免"电话接通了视频还在响"
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private boolean focusHeld;
    private boolean pausedByFocusLoss;  // 焦点丢失导致的暂停（焦点回来时自动续播）
    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            // 拔耳机：立即暂停，并从桌面消失的声音不会突然从扬声器爆出来
            if (playing) pauseForFocusLoss();
        }
    };
    private boolean noisyRegistered;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Engine.attach(this);
        videoUrl = getIntent().getStringExtra(EXTRA_VIDEO);
        audioUrl = getIntent().getStringExtra(EXTRA_AUDIO);
        loop = getIntent().getBooleanExtra(EXTRA_LOOP, false);
        String title = getIntent().getStringExtra(EXTRA_TITLE);
        if (videoUrl == null || videoUrl.isEmpty()) {
            finish();
            return;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        buildUi(title);
        hideSystemBars();
        startPlayers();
    }

    // ---------------- UI ----------------

    private void buildUi(String title) {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        texture = new TextureView(this);
        texture.setOpaque(true);
        root.addView(texture, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        centerText = new TextView(this);
        centerText.setTextColor(0xFFB0B0B0);
        centerText.setTextSize(13);
        centerText.setGravity(Gravity.CENTER);
        centerText.setText("加载中…");
        root.addView(centerText, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        // 顶部：返回 + 标题
        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(8), dp(10), dp(12), dp(10));
        topBar.setBackgroundColor(0xB3000000);

        TextView back = textButton("返回");
        back.setOnClickListener(v -> onBackPressed());
        topBar.addView(back);

        titleView = new TextView(this);
        titleView.setText(title == null ? "" : title);
        titleView.setTextColor(Color.WHITE);
        titleView.setTextSize(13);
        titleView.setMaxLines(1);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = dp(6);
        topBar.addView(titleView, tlp);
        root.addView(topBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        // 底部：进度 + 控制
        bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.VERTICAL);
        bottomBar.setPadding(dp(14), dp(8), dp(14), dp(14));
        bottomBar.setBackgroundColor(0xB3000000);

        LinearLayout timeRow = new LinearLayout(this);
        timeRow.setOrientation(LinearLayout.HORIZONTAL);
        timeRow.setGravity(Gravity.CENTER_VERTICAL);

        timeText = new TextView(this);
        timeText.setTextColor(Color.WHITE);
        timeText.setTextSize(11);
        timeText.setText("0:00 / 0:00");
        timeRow.addView(timeText);

        seekBar = new SeekBar(this);
        seekBar.setProgressTintList(android.content.res.ColorStateList.valueOf(Color.WHITE));
        seekBar.setThumbTintList(android.content.res.ColorStateList.valueOf(Color.WHITE));
        seekBar.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(0x66FFFFFF));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, dp(32), 1f);
        slp.leftMargin = dp(10);
        timeRow.addView(seekBar, slp);
        bottomBar.addView(timeRow);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER_VERTICAL);
        btnRow.setPadding(0, dp(2), 0, 0);

        playBtn = textButton("播放");
        playBtn.setOnClickListener(v -> togglePlay());
        btnRow.addView(playBtn);

        // 中间留白，齿轮固定在右下角（原生播放器那种布局）
        btnRow.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));

        gearBtn = textButton("设置");
        gearBtn.setOnClickListener(v -> toggleSettings());
        btnRow.addView(gearBtn);

        bottomBar.addView(btnRow);
        root.addView(bottomBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (fromUser) timeText.setText(fmt(progress) + " / " + fmt(durationMs));
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {
                dragging = true;
                showControls();
            }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                dragging = false;
                seekTo(sb.getProgress());
                scheduleHide();
            }
        });

        // 点画面显隐控件
        texture.setOnClickListener(v -> {
            if (settingsPanel != null && settingsPanel.getVisibility() == View.VISIBLE) {
                settingsPanel.setVisibility(View.GONE);
                return;
            }
            if (controlsShown) hideControlsNow();
            else showControls();
        });

        buildSettingsPanel();
        setContentView(root);
    }

    /** 右下角齿轮展开的面板：倍速、画面比例、全屏。 */
    private void buildSettingsPanel() {
        settingsPanel = new LinearLayout(this);
        settingsPanel.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xE61C1C1E);
        bg.setCornerRadius(dp(16));
        settingsPanel.setBackground(bg);
        settingsPanel.setPadding(dp(14), dp(12), dp(14), dp(12));
        settingsPanel.setVisibility(View.GONE);

        TextView t = new TextView(this);
        t.setText("播放设置");
        t.setTextColor(0xFFFFFFFF);
        t.setTextSize(13);
        t.setTypeface(android.graphics.Typeface.create("sans-serif-medium", 0));
        settingsPanel.addView(t);

        settingsPanel.addView(panelLabel("倍速"));
        LinearLayout speedRow = new LinearLayout(this);
        speedRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < SPEEDS.length; i++) {
            final int idx = i;
            TextView c = chip(fmtSpeed(SPEEDS[i]));
            speedChips[i] = c;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(34), 1f);
            lp.rightMargin = i == SPEEDS.length - 1 ? 0 : dp(4);
            speedRow.addView(c, lp);
            c.setOnClickListener(v -> pickSpeed(idx));
        }
        settingsPanel.addView(speedRow);

        settingsPanel.addView(panelLabel("画面"));
        LinearLayout scaleRow = new LinearLayout(this);
        scaleRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < SCALE_LABEL.length; i++) {
            final int idx = i;
            TextView c = chip(SCALE_LABEL[i]);
            scaleChips[i] = c;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(34), 1f);
            lp.rightMargin = i == SCALE_LABEL.length - 1 ? 0 : dp(4);
            scaleRow.addView(c, lp);
            c.setOnClickListener(v -> pickScale(idx));
        }
        settingsPanel.addView(scaleRow);

        fullRow = chip("全屏");
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(38));
        flp.topMargin = dp(10);
        settingsPanel.addView(fullRow, flp);
        fullRow.setOnClickListener(v -> {
            toggleFullscreen();
            refreshSettings();
        });

        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
                dp(268), ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.gravity = Gravity.BOTTOM | Gravity.END;
        plp.rightMargin = dp(12);
        plp.bottomMargin = dp(96);
        root.addView(settingsPanel, plp);
        refreshSettings();
    }

    private TextView panelLabel(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(0x99FFFFFF);
        t.setTextSize(11);
        t.setPadding(0, dp(10), 0, dp(6));
        return t;
    }

    private TextView chip(String label) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(12);
        t.setGravity(Gravity.CENTER);
        t.setTextColor(Color.WHITE);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0x33FFFFFF);
        bg.setCornerRadius(dp(9));
        t.setBackground(bg);
        return t;
    }

    private void toggleSettings() {
        if (settingsPanel == null) return;
        boolean show = settingsPanel.getVisibility() != View.VISIBLE;
        settingsPanel.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) {
            refreshSettings();
            showControls();
            main.removeCallbacks(hideControls);
        } else {
            scheduleHide();
        }
    }

    private void refreshSettings() {
        for (int i = 0; i < speedChips.length; i++) {
            if (speedChips[i] == null) continue;
            boolean on = i == speedIdx;
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(on ? 0xFFFFFFFF : 0x33FFFFFF);
            bg.setCornerRadius(dp(9));
            speedChips[i].setBackground(bg);
            speedChips[i].setTextColor(on ? 0xFF000000 : Color.WHITE);
        }
        for (int i = 0; i < scaleChips.length; i++) {
            if (scaleChips[i] == null) continue;
            boolean on = i == scaleMode;
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(on ? 0xFFFFFFFF : 0x33FFFFFF);
            bg.setCornerRadius(dp(9));
            scaleChips[i].setBackground(bg);
            scaleChips[i].setTextColor(on ? 0xFF000000 : Color.WHITE);
        }
        if (fullRow != null) fullRow.setText(fullscreen ? "退出全屏" : "全屏");
    }

    private void pickSpeed(int idx) {
        speedIdx = idx;
        float s = SPEEDS[idx];
        boolean wasPlaying = playing;
        applySpeed(s);
        if (!wasPlaying) {
            try {
                if (video != null && video.isPlaying()) video.pause();
                if (hasAudio && audio != null && audio.isPlaying()) audio.pause();
            } catch (Exception ignored) {
            }
        }
        refreshSettings();
        showControls();
    }

    private void pickScale(int idx) {
        scaleMode = idx;
        applyScale();
        refreshSettings();
        showControls();
    }

    private TextView textButton(String label) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextColor(Color.WHITE);
        t.setTextSize(13);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(12), dp(7), dp(12), dp(7));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0x33FFFFFF);
        bg.setCornerRadius(dp(8));
        t.setBackground(bg);
        return t;
    }

    private LinearLayout.LayoutParams btnLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
        lp.leftMargin = dp(8);
        return lp;
    }

    // ---------------- 播放引擎 ----------------

    private Map<String, String> headers(String url) {
        Map<String, String> h = new HashMap<>();
        h.put("User-Agent", Engine.uaFor(url));
        String referer = Engine.refererFor(url);
        if (referer != null) h.put("Referer", referer);
        return h;
    }

    /** 去掉自定义 UA / Referer 重开一次，专治「换个头就 403」的 CDN。 */
    private void retryPlain() {
        try {
            if (video != null) {
                // 播放中途出错时记下进度，重试成功后续播（否则画面停在 Prepared、音频继续 → 冻结）
                final int resumePos = started ? video.getCurrentPosition() : 0;
                try {
                    video.reset();
                } catch (Throwable ignored) {
                }
                videoReady = false;
                if (surface != null) video.setSurface(surface);
                video.setVolume(hasAudio ? 0f : 1f, hasAudio ? 0f : 1f);
                video.setDataSource(videoUrl);
                video.setOnPreparedListener(mp -> {
                    videoReady = true;
                    videoW = mp.getVideoWidth();
                    videoH = mp.getVideoHeight();
                    if (mp.getDuration() > 0) durationMs = mp.getDuration();
                    if (loop) {
                        try {
                            mp.setLooping(true);
                        } catch (Throwable ignored) {
                        }
                    }
                    applyScale();
                    if (resumePos > 0) {
                        // started 已为 true，maybeStart 会跳过；这里直接续播两个轨
                        // video.reset() 清掉了倍速，必须重新应用（否则视频 1x、音频原倍速 → 音画错位）
                        applySpeed(SPEEDS[speedIdx]);
                        if (!requestFocus()) {
                            playing = false;
                            updatePlayBtn();
                            return;
                        }
                        try {
                            video.seekTo(resumePos);
                            if (hasAudio && audio != null) {
                                audio.seekTo(resumePos);
                                audio.start();
                            }
                            video.start();
                            playing = true;
                            buffering = false;
                            centerText.setVisibility(View.GONE);
                            updatePlayBtn();
                            scheduleHide();
                            main.removeCallbacks(ticker);
                            main.post(ticker);
                        } catch (Throwable ignored) {
                            fail("恢复播放失败");
                        }
                    } else {
                        maybeStart();
                    }
                });
                video.setOnErrorListener((mp, what, extra) -> {
                    fail("视频流播放失败（" + what + "/" + extra + "）");
                    return true;
                });
                video.setOnInfoListener((mp, what, extra) -> {
                    // 重试重建监听器时不能丢：否则「缓冲中…」永远不消失
                    if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) {
                        buffering = true;
                        centerText.setText("缓冲中…");
                        centerText.setVisibility(View.VISIBLE);
                    } else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) {
                        buffering = false;
                        centerText.setVisibility(View.GONE);
                    }
                    return false;
                });
                video.setOnCompletionListener(mp -> {
                    if (loop) {
                        try {
                            mp.seekTo(0);
                            mp.start();
                        } catch (Throwable ignored) {
                        }
                        return;
                    }
                    if (!hasAudio) onEnded();
                });
                video.prepareAsync();
            }
        } catch (Throwable ignored) {
        }
    }

    private void startPlayers() {
        hasAudio = audioUrl != null && !audioUrl.isEmpty();
        try {
            video = new MediaPlayer();
            // DASH 视频轨没有音轨，静音避免叠加；单文件 mp4 自带声音，正常出声
            video.setVolume(hasAudio ? 0f : 1f, hasAudio ? 0f : 1f);
            if (surface != null) video.setSurface(surface);
            video.setDataSource(this, Uri.parse(videoUrl), headers(videoUrl));
            video.setOnPreparedListener(mp -> {
                videoReady = true;
                videoW = mp.getVideoWidth();
                videoH = mp.getVideoHeight();
                if (mp.getDuration() > 0) durationMs = mp.getDuration();
                applyScale();
                if (loop) {
                    try {
                        mp.setLooping(true);
                    } catch (Throwable ignored) {
                    }
                }
                maybeStart();
            });
            video.setOnErrorListener((mp, what, extra) -> {
                // 少数 CDN 对自定义请求头敏感：失败一次就退回裸请求再试
                if (retryCount == 0) {
                    retryCount++;
                    retryPlain();
                    return true;
                }
                fail("视频流播放失败（" + what + "/" + extra + "）");
                return true;
            });
            video.setOnInfoListener((mp, what, extra) -> {
                if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) {
                    buffering = true;
                    centerText.setText("缓冲中…");
                    centerText.setVisibility(View.VISIBLE);
                } else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) {
                    buffering = false;
                    if (!started) {
                        centerText.setText("加载中…");
                    } else {
                        centerText.setVisibility(View.GONE);
                    }
                }
                return false;
            });
            video.setOnCompletionListener(mp -> {
                if (loop) {
                    try {
                        mp.seekTo(0);
                        mp.start();
                    } catch (Throwable ignored) {
                    }
                    return;
                }
                if (!hasAudio) onEnded();
            });
            video.prepareAsync();

            if (hasAudio) {
                audio = new MediaPlayer();
                audio.setDataSource(this, Uri.parse(audioUrl), headers(audioUrl));
                audio.setOnPreparedListener(mp -> {
                    audioReady = true;
                    if (durationMs <= 0 && mp.getDuration() > 0) durationMs = mp.getDuration();
                    maybeStart();
                });
                audio.setOnErrorListener((mp, what, extra) -> {
                    // 音频轨挂了就退化成静音播放，不打断视频
                    hasAudio = false;
                    audioReady = true;
                    main.post(PlayerActivity.this::releaseAudio);
                    try {
                        if (video != null) video.setVolume(1f, 1f);
                    } catch (Exception ignored) {
                    }
                    maybeStart();
                    return true;
                });
                audio.setOnCompletionListener(mp -> {
                    // 音频轨常比视频短几百 ms：视频还没到末尾就别急着结束，等视频播完
                    if (video != null && durationMs > 0) {
                        try {
                            if (video.getCurrentPosition() < durationMs - 1500) return;
                        } catch (Exception ignored) {
                        }
                    }
                    onEnded();
                });
                audio.prepareAsync();
            } else {
                audioReady = true;
            }
        } catch (Exception e) {
            fail(e.getMessage() == null ? "播放器初始化失败" : e.getMessage());
        }

        texture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                // 极端情况下 Texture 重建会再调一次，先把旧的 release 掉，别泄漏 native 对象
                if (surface != null) releaseSurface();
                surface = new Surface(st);
                if (video != null) {
                    try {
                        video.setSurface(surface);
                    } catch (Exception ignored) {
                    }
                }
                applyScale();
            }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
                applyScale();
            }
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                // 先让 MediaPlayer 松手，再 release Surface；只置 null 不 release 会一直泄漏 native 对象
                // （表现是反复进出播放器后黑屏）
                if (video != null) {
                    try {
                        video.setSurface(null);
                    } catch (Throwable ignored) {
                    }
                }
                releaseSurface();
                return true;
            }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture st) {
            }
        });
    }

    /** 释放 native Surface。 */
    private void releaseSurface() {
        Surface s = surface;
        surface = null;
        if (s == null) return;
        try {
            s.release();
        } catch (Throwable ignored) {
        }
    }

    private void maybeStart() {
        if (released || started) return;
        if (!videoReady || !audioReady) return;
        started = true;
        updateDurationUi();
        ended = false;
        applySpeed(SPEEDS[speedIdx]);
        if (pauseOnStart) {
            // 准备期间已切到后台/熄屏：直接停在暂停状态，不要先 start 再 pause（会出一声）
            pauseOnStart = false;
            playing = false;
            centerText.setVisibility(View.GONE);
            updatePlayBtn();
            return;
        }
        // 自动播放也要先拿音频焦点：拿不到就停在暂停态，
        // 否则来电时视频还在响（用户反馈过的问题）。
        if (!requestFocus()) {
            playing = false;
            centerText.setVisibility(View.GONE);
            updatePlayBtn();
            return;
        }
        try {
            if (hasAudio && audio != null) audio.start();
            video.start();
            playing = true;
            centerText.setVisibility(View.GONE);
            updatePlayBtn();
            scheduleHide();
            main.removeCallbacks(ticker);
            main.post(ticker);
        } catch (Exception e) {
            fail("开始播放失败");
        }
    }

    private void applySpeed(float s) {
        if (!started) return;
        try {
            if (video != null && videoReady) {
                video.setPlaybackParams(new PlaybackParams().setSpeed(s).setPitch(1f));
            }
        } catch (Exception ignored) {
        }
        try {
            if (hasAudio && audio != null && audioReady) {
                audio.setPlaybackParams(new PlaybackParams().setSpeed(s).setPitch(1f));
            }
        } catch (Exception ignored) {
        }
    }

    /** 按视频真实宽高比把画面摆正：适应=留黑边，铺满=裁边，拉伸=拉满（会变形）。 */
    private void applyScale() {
        if (texture == null) return;
        int vw = texture.getWidth();
        int vh = texture.getHeight();
        if (vw <= 0 || vh <= 0 || videoW <= 0 || videoH <= 0) return;
        float[] sc = scaleFor(vw, vh, videoW, videoH, scaleMode);
        if (sc == null) {
            texture.setTransform(new Matrix()); // 拉伸：TextureView 默认就是把内容铺满
            return;
        }
        Matrix m = new Matrix();
        m.setScale(sc[0], sc[1], vw / 2f, vh / 2f);
        texture.setTransform(m);
    }

    /**
     * 算 TextureView 的缩放系数。TextureView 默认把视频内容拉伸铺满整个 View，
     * 所以「适应/铺满」只需在此基础上按比例收缩，再以 View 中心为轴放大回去。
     * 返回 null 表示不需要变换（拉伸模式）。
     */
    static float[] scaleFor(int viewW, int viewH, int videoW, int videoH, int mode) {
        if (viewW <= 0 || viewH <= 0 || videoW <= 0 || videoH <= 0) return null;
        if (mode == SCALE_STRETCH) return null;
        float kFit = Math.min((float) viewW / videoW, (float) viewH / videoH);
        float kMax = Math.max((float) viewW / videoW, (float) viewH / videoH);
        float k = mode == SCALE_CROP ? kMax : kFit;
        return new float[]{k * videoW / viewW, k * videoH / viewH};
    }

    private void togglePlay() {
        if (released) return;
        if (!started) return;
        try {
            if (playing) {
                pausePlayback();
            } else {
                // 恢复播放前先拿音频焦点：拿不到就不播（来电/其他 App 正在出声）
                if (!requestFocus()) return;
                if (ended) {
                    ended = false;
                    seekTo(0);
                }
                if (video != null) video.start();
                if (hasAudio && audio != null) audio.start();
                playing = true;
                pausedByFocusLoss = false;
                main.removeCallbacks(ticker);
                main.post(ticker);
            }
        } catch (Exception ignored) {
        }
        updatePlayBtn();
        scheduleHide();
    }

    /** 只暂停播放器，不改焦点持有状态（焦点丢失时调用）。 */
    private void pausePlayback() {
        try {
            if (video != null) video.pause();
            if (hasAudio && audio != null) audio.pause();
        } catch (Exception ignored) {
        }
        playing = false;
    }

    /** 焦点丢失导致的暂停：记下标记，焦点回来时自动续播。 */
    private void pauseForFocusLoss() {
        if (!playing) return;
        pausePlayback();
        pausedByFocusLoss = true;
        updatePlayBtn();
    }

    // ---------------- 音频焦点 ----------------

    private final AudioManager.OnAudioFocusChangeListener focusListener = new AudioManager.OnAudioFocusChangeListener() {
        @Override
        public void onAudioFocusChange(int change) {
            if (released) return;
            switch (change) {
                case AudioManager.AUDIOFOCUS_LOSS:
                case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                    // 来电/闹钟：暂停。短暂丢失（LOSS_TRANSIENT）回来后自动续播，
                    // 永久丢失（LOSS）回来后不自动续播，让用户自己点。
                    main.post(() -> {
                        pauseForFocusLoss();
                        if (change == AudioManager.AUDIOFOCUS_LOSS) pausedByFocusLoss = false;
                    });
                    break;
                case AudioManager.AUDIOFOCUS_GAIN:
                    main.post(() -> {
                        if (pausedByFocusLoss && !released && started) {
                            // 焦点回来了：恢复音量并续播
                            if (video != null) video.setVolume(1f, 1f);
                            if (hasAudio && audio != null) audio.setVolume(1f, 1f);
                            togglePlay();
                        }
                    });
                    break;
                case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                    // 导航语音等：降低音量而不是暂停
                    main.post(() -> {
                        if (video != null) video.setVolume(0.2f, 0.2f);
                        if (hasAudio && audio != null) audio.setVolume(0.2f, 0.2f);
                    });
                    break;
            }
        }
    };

    /** 申请音频焦点。成功返回 true；失败时不该开始播放。 */
    private boolean requestFocus() {
        if (audioManager == null) {
            audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        }
        if (audioManager == null) return true;  // 拿不到服务就放行，别挡住播放
        int result;
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            if (focusRequest == null) {
                AudioFocusRequest.Builder b = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setOnAudioFocusChangeListener(focusListener)
                        .setAcceptsDelayedFocusGain(false);
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    b.setAudioAttributes(new android.media.AudioAttributes.Builder()
                            .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE).build());
                }
                focusRequest = b.build();
            }
            result = audioManager.requestAudioFocus(focusRequest);
        } else {
            result = audioManager.requestAudioFocus(focusListener,
                    AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
        }
        focusHeld = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        return focusHeld;
    }

    private void abandonFocus() {
        if (audioManager == null || !focusHeld) return;
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26 && focusRequest != null) {
                audioManager.abandonAudioFocusRequest(focusRequest);
            } else {
                audioManager.abandonAudioFocus(focusListener);
            }
        } catch (Exception ignored) {
        }
        focusHeld = false;
    }

    private void seekTo(int ms) {
        ended = false;
        try {
            if (video != null && videoReady) video.seekTo(ms);
        } catch (Exception ignored) {
        }
        try {
            if (hasAudio && audio != null && audioReady) audio.seekTo(ms);
        } catch (Exception ignored) {
        }
        updatePlayBtn();
    }

    private int positionMs() {
        // 以视频轨为主时钟（音画纠偏本来就拿视频当主钟）。
        // 之前优先取音频位置：音轨比视频短时 audio 停在末尾，进度条会冻结最后 1~2 秒。
        int vp = -1;
        try {
            if (video != null) vp = video.getCurrentPosition();
        } catch (Exception ignored) {
        }
        if (vp >= 0) return vp;
        try {
            if (hasAudio && audio != null) return audio.getCurrentPosition();
        } catch (Exception ignored) {
        }
        return 0;
    }

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (released) return;
            int dur = durationMs > 0 ? durationMs : 0;
            if (!dragging) {
                int pos = positionMs();
                if (dur > 0) {
                    seekBar.setMax(dur);
                    seekBar.setProgress(Math.min(pos, dur));
                }
                timeText.setText(fmt(pos) + " / " + fmt(dur));
            }
            // 音画漂移超过 500ms 就把音频轨拉回视频轨位置；缓冲期间视频位置停滞，纠偏会把音频反复回拉
            if (playing && hasAudio && !buffering && audio != null && video != null) {
                try {
                    int vp = video.getCurrentPosition();
                    int ap = audio.getCurrentPosition();
                    if (Math.abs(vp - ap) > 500) audio.seekTo(vp);
                } catch (Exception ignored) {
                }
            }
            if (playing) main.postDelayed(this, 500);
        }
    };

    private void onEnded() {
        if (released) return;
        playing = false;
        ended = true;
        main.removeCallbacks(ticker);
        seekBar.setProgress(seekBar.getMax());
        updatePlayBtn();
        showControls();
    }

    private void updatePlayBtn() {
        if (playBtn == null) return;
        if (!started) {
            playBtn.setText("播放");
            return;
        }
        playBtn.setText(playing ? "暂停" : (ended ? "重播" : "播放"));
    }

    private void updateDurationUi() {
        int dur = durationMs > 0 ? durationMs : 0;
        seekBar.setMax(Math.max(1, dur));
        timeText.setText("0:00 / " + fmt(dur));
    }

    private void releaseAudio() {
        try {
            if (audio != null) {
                audio.reset();
                audio.release();
            }
        } catch (Exception ignored) {
        }
        audio = null;
    }

    private void fail(String msg) {
        if (released) return;
        playing = false;
        updatePlayBtn();
        centerText.setText(msg);
        centerText.setVisibility(View.VISIBLE);
        showControls();
    }

    // ---------------- 全屏与控件显隐 ----------------

    private void toggleFullscreen() {
        fullscreen = !fullscreen;
        setRequestedOrientation(fullscreen
                ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        refreshSettings();
        main.postDelayed(this::applyScale, 250);
        showControls();
    }

    private void hideSystemBars() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    private void showControls() {
        controlsShown = true;
        if (topBar != null) topBar.setVisibility(View.VISIBLE);
        if (bottomBar != null) bottomBar.setVisibility(View.VISIBLE);
        scheduleHide();
    }

    private void hideControlsNow() {
        controlsShown = false;
        if (topBar != null) topBar.setVisibility(View.GONE);
        if (bottomBar != null) bottomBar.setVisibility(View.GONE);
        main.removeCallbacks(hideControls);
    }

    private void scheduleHide() {
        main.removeCallbacks(hideControls);
        main.postDelayed(hideControls, 3500);
    }

    private final Runnable hideControls = new Runnable() {
        @Override public void run() {
            if (playing) hideControlsNow();
        }
    };

    // ---------------- 生命周期 ----------------

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        main.post(this::applyScale);
    }

    @Override
    protected void onStart() {
        super.onStart();
        try {
            registerReceiver(noisyReceiver,
                    new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));
            noisyRegistered = true;
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onStop() {
        if (noisyRegistered) {
            try {
                unregisterReceiver(noisyReceiver);
            } catch (Throwable ignored) {
            }
            noisyRegistered = false;
        }
        super.onStop();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (playing) pausePlayback();
        else if (!started) pauseOnStart = true;
    }

    @Override
    public void onBackPressed() {
        if (fullscreen) {
            toggleFullscreen();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        released = true;
        main.removeCallbacksAndMessages(null);
        playing = false;
        abandonFocus();
        try {
            if (video != null) {
                video.reset();
                video.release();
            }
        } catch (Exception ignored) {
        }
        video = null;
        releaseAudio();
        // Surface 是 native 对象，不 release 会一直泄漏（反复进出播放器后黑屏）
        releaseSurface();
        super.onDestroy();
    }

    // ---------------- 小工具 ----------------

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    static String fmtSpeed(float s) {
        String t = String.format(java.util.Locale.US, "%.2f", s);
        while (t.length() > 1 && t.endsWith("0")) t = t.substring(0, t.length() - 1); // 1.00→1x，0.50→0.5x
        if (t.endsWith(".")) t = t.substring(0, t.length() - 1);
        return t + "x";
    }

    private static String fmt(int ms) {
        int total = Math.max(0, ms) / 1000;
        int m = total / 60;
        int s = total % 60;
        if (m >= 60) return (m / 60) + ":" + String.format(java.util.Locale.US, "%02d", m % 60) + ":" + String.format(java.util.Locale.US, "%02d", s);
        return m + ":" + String.format(java.util.Locale.US, "%02d", s);
    }
}
