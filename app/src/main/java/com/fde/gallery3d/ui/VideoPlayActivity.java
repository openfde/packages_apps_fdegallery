/*
 * Copyright (C) 2018 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.fde.gallery3d.ui;

import android.app.AlertDialog;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.webkit.MimeTypeMap;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.window.OnBackInvokedDispatcher;

import androidx.documentfile.provider.DocumentFile;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.common.util.Util;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.ui.PlayerView;

import com.fde.gallery3d.R;
import com.fde.gallery3d.ui.base.BaseActivity;
import com.fde.gallery3d.ui.bean.Multimedia;
import com.fde.gallery3d.ui.dlna.CastDeviceListDialog;
import com.fde.gallery3d.ui.dlna.DlnaDevice;
import com.fde.gallery3d.ui.dlna.DlnaRendererManager;
import com.fde.gallery3d.ui.dlna.DlnaRendererService;
import com.fde.gallery3d.ui.dlna.VideoCastController;
import com.fde.gallery3d.ui.utils.FileUtils;
import com.fde.gallery3d.ui.utils.LogTools;
import com.fde.gallery3d.ui.utils.StringUtils;

import java.io.File;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class VideoPlayActivity extends BaseActivity {

    /**
     * Extra marking that this window was launched to render an incoming DLNA
     * stream (someone cast a video INTO FdeGallery). UI for casting OUT is
     * hidden in that mode and playback is driven by the remote controller.
     */
    public static final String EXTRA_DLNA_RENDERER = "dlna_renderer";

    private ExoPlayer player;
    private PlayerView playerView;
    private Multimedia videoData;

    ImageView imgDetails;
    ImageView imgCast;
    LinearLayout layoutCastBar;
    TextView tvCastStatus;
    ImageView imgCastPause;
    ImageView imgCastStop;

    Context context;

    // DLNA 接收端：本窗口作为远程控制器(viewer APP)的播放目标
    private boolean isDmrSession;
    private DlnaRendererManager dmrManager;

    private VideoCastController castController;
    private volatile boolean lastCastPlaySent;
    private volatile boolean lastCastPauseSent;

    // 本地播放器状态同步到电视 / DLNA 设备（播放、暂停、拖动）
    // Media3 把 ExoPlayer2 的 onPlayerStateChanged(playWhenReady, playbackState)
    // 拆分成了 onPlaybackStateChanged / onPlayWhenReadyChanged 两个回调，
    // 这里统一收口到 syncCastPlayPause() 用当前播放器状态做幂等同步。
    private final Player.Listener playerEventListener = new Player.Listener() {
        @Override
        public void onPlaybackStateChanged(int playbackState) {
            syncCastPlayPause();
        }

        @Override
        public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
            syncCastPlayPause();
        }

        private void syncCastPlayPause() {
            updateCastPauseIcon();
            VideoCastController c = castController;
            if (c == null || !c.isCasting() || player == null
                    || player.getPlaybackState() != Player.STATE_READY) {
                return;
            }
            if (player.getPlayWhenReady()) {
                if (!lastCastPlaySent) {
                    c.play();
                    lastCastPlaySent = true;
                    lastCastPauseSent = false;
                }
            } else {
                if (!lastCastPauseSent) {
                    c.pause();
                    lastCastPauseSent = true;
                    lastCastPlaySent = false;
                }
            }
        }

        // Media3 移除了 onSeekProcessed，改为在位置跳变回调里通过
        // DISCONTINUITY_REASON_SEEK 判断“一次 seek 已生效”。
        @Override
        public void onPositionDiscontinuity(Player.PositionInfo oldPosition,
                                            Player.PositionInfo newPosition, int reason) {
            if (reason != Player.DISCONTINUITY_REASON_SEEK) {
                return;
            }
            VideoCastController c = castController;
            if (c != null && c.isConnected() && player != null) {
                c.seekTo(player.getCurrentPosition());
            }
        }
    };

    private final VideoCastController.Listener castListener = new VideoCastController.Listener() {
        @Override
        public void onDevicesChanged(List<DlnaDevice> devices) {
        }

        @Override
        public void onScanFinished() {
        }

        @Override
        public void onStateChanged(VideoCastController.State state, DlnaDevice device, String message) {
            switch (state) {
                case CONNECTING:
                    showCastBar();
                    imgCastPause.setVisibility(View.GONE);
                    tvCastStatus.setText(device != null
                            ? getString(R.string.cast_connecting, device.getFriendlyName())
                            : getString(R.string.cast_connecting, ""));
                    break;
                case CONNECTED:
                    showCastBar();
                    imgCastPause.setVisibility(View.VISIBLE);
                    lastCastPlaySent = true;
                    lastCastPauseSent = false;
                    tvCastStatus.setText(device != null
                            ? getString(R.string.cast_connected, device.getFriendlyName())
                            : "");
                    // 投屏后与本地进度对齐，电视端从本地当前进度开始播放
                    if (player != null && player.getCurrentPosition() > 0) {
                        castController.seekTo(player.getCurrentPosition());
                    }
                    updateCastPauseIcon();
                    break;
                case FAILED:
                    hideCastBar();
                    showShortToast(getString(R.string.cast_connecting_failed,
                            message == null ? "" : message));
                    break;
                case IDLE:
                case SCANNING:
                default:
                    hideCastBar();
                    break;
            }
        }
    };

    // DLNA 接收端：由 DlnaRendererManager（远程控制器下发 SOAP 指令后）在主线程调用
    private final DlnaRendererManager.RendererPlayer dmrPlayer =
            new DlnaRendererManager.RendererPlayer() {
                @Override
                public void remotePlay() {
                    if (player != null) {
                        player.setPlayWhenReady(true);
                    }
                }

                @Override
                public void remotePause() {
                    if (player != null) {
                        player.setPlayWhenReady(false);
                    }
                }

                @Override
                public void remoteStop() {
                    if (player != null) {
                        player.setPlayWhenReady(false);
                        player.seekTo(0);
                    }
                }

                @Override
                public void remoteSeekTo(long positionMs) {
                    if (player != null) {
                        player.seekTo(positionMs);
                    }
                }

                @Override
                public void remoteSetVolume(float volume) {
                    if (player != null) {
                        player.setVolume(Math.max(0f, Math.min(1f, volume)));
                    }
                }

                @Override
                public long getPositionMs() {
                    return player != null ? player.getCurrentPosition() : 0L;
                }
            };

    // DLNA 接收端：把本地播放器的播放/暂停/进度/结束状态回告给渲染端管理器
    private final Player.Listener dmrEventListener =
            new Player.Listener() {
                @Override
                public void onPlaybackStateChanged(int playbackState) {
                    if (dmrManager == null) {
                        return;
                    }
                    if (playbackState == Player.STATE_READY && player != null) {
                        dmrManager.reportDuration(player.getDuration());
                    }
                    if (playbackState == Player.STATE_ENDED) {
                        dmrManager.reportEnded();
                    }
                    dmrManager.reportPlayerState(
                            player != null && player.getPlayWhenReady());
                }

                @Override
                public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
                    if (dmrManager != null) {
                        dmrManager.reportPlayerState(playWhenReady);
                    }
                }

                @Override
                public void onPositionDiscontinuity(Player.PositionInfo oldPosition,
                                                    Player.PositionInfo newPosition,
                                                    int reason) {
                    if (reason != Player.DISCONTINUITY_REASON_SEEK) {
                        return;
                    }
                    if (dmrManager != null && player != null) {
                        dmrManager.reportSeekPosition(player.getCurrentPosition());
                    }
                }
            };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_video_play);
        context = this;
        playerView = findViewById(R.id.player_view);
        imgDetails = (ImageView) findViewById(R.id.imgDetails);
        imgCast = (ImageView) findViewById(R.id.imgCast);
        layoutCastBar = (LinearLayout) findViewById(R.id.layoutCastBar);
        tvCastStatus = (TextView) findViewById(R.id.tvCastStatus);
        imgCastPause = (ImageView) findViewById(R.id.imgCastPause);
        imgCastStop = (ImageView) findViewById(R.id.imgCastStop);

        videoData = (Multimedia) getIntent().getSerializableExtra("video_data");
        if (videoData == null) {
            Uri imageUri = getIntent().getData();
            DocumentFile documentFile = DocumentFile.fromSingleUri(context, imageUri);
            String realPath = StringUtils.ToString(documentFile.getUri());
            videoData = FileUtils.getMultimediaByPath(context, documentFile.getName());
            if (videoData == null) {
                videoData = new Multimedia();
                videoData.setPath(realPath);
            }
        }

        // DLNA 接收端：其它视频 App 投到本机的流，播放窗口由渲染端控制，隐藏“投出去”的入口
        isDmrSession = getIntent().getBooleanExtra(EXTRA_DLNA_RENDERER, false);
        if (isDmrSession) {
            imgCast.setVisibility(View.GONE);
            hideCastBar();
            dmrManager = DlnaRendererManager.get(this);
        }

        // 常驻 DLNA 接收端：即使从外部链接直接进入播放页（未经过 MainActivity）也保持可被发现
        DlnaRendererService.start(this);

        castController = new VideoCastController(this);
        castController.addListener(castListener);

        initializePlayer();

        // DLNA 接收端：把本窗口注册为活跃渲染目标，按当前传输状态恢复播放
        if (isDmrSession && videoData != null && videoData.getPath() != null) {
            dmrManager.attachPlayer(dmrPlayer, videoData.getPath());
        }
//        initPlayer();


        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                () -> {
                    Log.d("BackTest", "OnBackInvokedCallback");
                    finish();
                }
        );


        imgDetails.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                AlertDialog.Builder builder = new AlertDialog.Builder(context, com.fde.imageeditlibrary.R.style.RoundedAlertDialog);
                builder.setTitle(R.string.details);
                builder.setMessage("title:  " + videoData.getTitle() + "\n"
//                        + "width:  " + videoData.getWidth() + "\n"
//                        + "height:  " + videoData.getHeight() + "\n"
                        + "date:  " + StringUtils.conversionTime(1000 * videoData.getDateTaken()) + "\n"
                        + "duration:  " + videoData.getDuration() / 1000 + "s\n"
                        + "path:  " + videoData.getPath() + "\n"
                );
                builder.show();
            }
        });

        // DLNA 投屏按钮：选择局域网中的电视 / DLNA 设备
        imgCast.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                openCastDevicePicker();
            }
        });

        // 投屏控制条：暂停 / 播放（同步到电视）
        imgCastPause.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                if (player != null && castController != null && castController.isCasting()) {
                    player.setPlayWhenReady(!player.getPlayWhenReady());
                    updateCastPauseIcon();
                }
            }
        });

        // 投屏控制条：断开投屏（本地继续播放）
        imgCastStop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                confirmStopCasting();
            }
        });
    }

    private void openCastDevicePicker() {
        if (castController == null) {
            return;
        }
        new CastDeviceListDialog(context, castController, new CastDeviceListDialog.OnDeviceSelectedListener() {
            @Override
            public void onDeviceSelected(DlnaDevice device) {
                startCasting(device);
            }
        }).show();
    }

    private void startCasting(DlnaDevice device) {
        if (castController == null || device == null) {
            return;
        }
        String path = videoData != null ? videoData.getPath() : null;
        String filePath = null;
        Uri contentUri = null;
        if (path != null) {
            if (path.startsWith("content://")) {
                contentUri = Uri.parse(path);
            } else if (path.startsWith("file://")) {
                filePath = path.substring("file://".length());
            } else {
                filePath = path;
            }
        }
        String title = videoData != null && videoData.getTitle() != null
                ? videoData.getTitle() : "Video";
        String mime = guessMime(path != null ? path : title);
        long durationMs = videoData != null ? videoData.getDuration() : 0;
        castController.cast(device, filePath, contentUri, title,
                mime, durationMs);
        lastCastPlaySent = false;
        lastCastPauseSent = false;
    }

    private void confirmStopCasting() {
        if (castController == null) {
            return;
        }
        DlnaDevice device = castController.getConnectedDevice();
        AlertDialog.Builder builder = new AlertDialog.Builder(context,
                com.fde.imageeditlibrary.R.style.RoundedAlertDialog);
        builder.setTitle(R.string.cast_stop_tip);
        builder.setMessage(getString(R.string.cast_disconnect_confirm,
                device != null ? device.getFriendlyName() : ""));
        builder.setPositiveButton(R.string.ok, (dialog, which) -> {
            lastCastPlaySent = false;
            lastCastPauseSent = false;
            castController.disconnect();
        });
        builder.setNegativeButton(R.string.cancel, null);
        builder.show();
    }

    private void showCastBar() {
        if (layoutCastBar != null) {
            layoutCastBar.setVisibility(View.VISIBLE);
        }
    }

    private void hideCastBar() {
        if (layoutCastBar != null) {
            layoutCastBar.setVisibility(View.GONE);
        }
    }

    private void updateCastPauseIcon() {
        if (imgCastPause == null) {
            return;
        }
        boolean playing = player != null && player.getPlayWhenReady();
        imgCastPause.setImageResource(playing ? R.drawable.ic_cast_pause : R.drawable.ic_cast_play);
        imgCastPause.setContentDescription(getString(
                playing ? R.string.cast_pause_tip : R.string.cast_play_tip));
    }

    private String guessMime(String pathOrName) {
        int dot = pathOrName == null ? -1 : pathOrName.lastIndexOf('.');
        String ext = dot >= 0 ? pathOrName.substring(dot + 1).toLowerCase(Locale.US) : "";
        String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        return mime != null ? mime : "video/mp4";
    }

    private void initializePlayer() {
        player = new ExoPlayer.Builder(context).build();
        player.addListener(playerEventListener);
        if (isDmrSession) {
            player.addListener(dmrEventListener);
        }
        playerView.setPlayer(player);

        try {
            Uri videoUri = buildVideoUri(videoData != null ? videoData.getPath() : null);
            if (videoUri == null) {
                return;
            }

            MediaSource mediaSource = createMediaSource(videoUri);

            if (player != null) {
                player.setMediaSource(mediaSource);
                player.prepare();
                // DLNA 接收端：仅当控制器已下发 Play 才自动播放，否则保持暂停待命
                boolean autoPlay = true;
                if (isDmrSession && dmrManager != null) {
                    autoPlay = DlnaRendererManager.STATE_PLAYING
                            .equals(dmrManager.getTransportState());
                }
                player.setPlayWhenReady(autoPlay);
            }

        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    /**
     * 腾讯视频 / B 站等 App 通过 DLNA 投屏时推的多是 HLS（.m3u8）流，必须用
     * {@code HlsMediaSource} 才能播放；本地/普通网络 MP4 仍走渐进的
     * {@code ProgressiveMediaSource}（Media3 中 ExtractorMediaSource 的替代品）。
     */
    private MediaSource createMediaSource(Uri uri) {
        if (isHls(uri)) {
            return new HlsMediaSource.Factory(buildHttpDataSourceFactory(uri))
                    .createMediaSource(MediaItem.fromUri(uri));
        }
        DefaultHttpDataSource.Factory httpDataSourceFactory =
                new DefaultHttpDataSource.Factory()
                        .setUserAgent(Util.getUserAgent(context, "Gallery3D"));
        DataSource.Factory factory = new DefaultDataSource.Factory(context, httpDataSourceFactory);
        return new ProgressiveMediaSource.Factory(factory)
                .createMediaSource(MediaItem.fromUri(uri));
    }

    /**
     * HLS 数据源：带常规 User-Agent，并补上与媒体同源的 Referer，
     * 提升腾讯视频 / 爱奇艺等防盗链流拉取成功率。
     */
    private DataSource.Factory buildHttpDataSourceFactory(Uri uri) {
//        DefaultHttpDataSource.Factory factory = new DefaultHttpDataSource.Factory()
//                .setUserAgent(Util.getUserAgent(context, "Gallery3D"));
//        if (uri != null && uri.isAbsolute() && uri.getHost() != null) {
//            String origin = uri.getScheme() + "://" + uri.getHost();
//            if (uri.getPort() >= 0) {
//                origin += ":" + uri.getPort();
//            }
//            Map<String, String> requestProperties = new HashMap<>();
//            requestProperties.put("Referer", origin);
//            factory.setDefaultRequestProperties(requestProperties);
//        }
//        return factory;
        return new DefaultHttpDataSource.Factory()
                .setUserAgent(Util.getUserAgent(context, "Gallery3D"));
    }

    private static boolean isHls(Uri uri) {
        if (uri == null) {
            return false;
        }
        return uri.toString().toLowerCase(Locale.US).contains("m3u8");
    }

    /**
     * Resolve a media string into a playable Uri: {@code content://} and
     * {@code http(s)://} (DLNA remote stream) are pushed straight to the
     * player, everything else is treated as a local file path.
     */
    private Uri buildVideoUri(String path) {
        if (path == null || path.isEmpty()) {
            return null;
        }
        if (path.startsWith("content://")
                || path.startsWith("http://")
                || path.startsWith("https://")
                || path.startsWith("rtsp://")) {
            return Uri.parse(path);
        }
        return Uri.fromFile(new File(path));
    }


    /**
     * release player
     */
    private void releasePlayer() {
    }

    @Override
    protected void onResume() {
        super.onResume();
        playerView.onResume();
    }

    @Override
    protected void onPause() {
        super.onPause();
        playerView.onPause();
        releasePlayer();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        LogTools.i("----------onDestroy---------");
        if (isDmrSession && dmrManager != null) {
            dmrManager.clearActivePlayer(dmrPlayer);
            dmrManager = null;
        }
        if (castController != null) {
            castController.removeListener(castListener);
            castController.disconnect();
            castController.release();
            castController = null;
        }
        if (player != null) {
            player.removeListener(playerEventListener);
            if (isDmrSession) {
                player.removeListener(dmrEventListener);
            }
            player.release();
        }
        player = null;
    }
}
