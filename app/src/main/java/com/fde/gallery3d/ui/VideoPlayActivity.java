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
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.webkit.MimeTypeMap;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.documentfile.provider.DocumentFile;

import com.fde.gallery3d.R;
import com.fde.gallery3d.ui.base.BaseActivity;
import com.fde.gallery3d.ui.bean.Multimedia;
import com.fde.gallery3d.ui.dlna.CastDeviceListDialog;
import com.fde.gallery3d.ui.dlna.DlnaDevice;
import com.fde.gallery3d.ui.dlna.VideoCastController;
import com.fde.gallery3d.ui.utils.FileUtils;
import com.fde.gallery3d.ui.utils.LogTools;
import com.fde.gallery3d.ui.utils.StringUtils;
import com.google.android.exoplayer2.ExoPlayerFactory;
import com.google.android.exoplayer2.Player;
import com.google.android.exoplayer2.SimpleExoPlayer;
import com.google.android.exoplayer2.source.ExtractorMediaSource;
import com.google.android.exoplayer2.source.MediaSource;
import com.google.android.exoplayer2.ui.PlayerView;
import com.google.android.exoplayer2.upstream.DefaultDataSourceFactory;
import com.google.android.exoplayer2.util.Util;

import java.io.File;
import java.util.List;
import java.util.Locale;

public class VideoPlayActivity extends BaseActivity {

    private SimpleExoPlayer player;
    private PlayerView playerView;
    private Multimedia videoData;

    ImageView imgDetails;
    ImageView imgCast;
    LinearLayout layoutCastBar;
    TextView tvCastStatus;
    ImageView imgCastPause;
    ImageView imgCastStop;

    Context context;

    private VideoCastController castController;
    private volatile boolean lastCastPlaySent;
    private volatile boolean lastCastPauseSent;

    // 本地播放器状态同步到电视 / DLNA 设备（播放、暂停、拖动）
    private final Player.DefaultEventListener playerEventListener = new Player.DefaultEventListener() {
        @Override
        public void onPlayerStateChanged(boolean playWhenReady, int playbackState) {
            updateCastPauseIcon();
            VideoCastController c = castController;
            if (c == null || !c.isCasting() || playbackState != Player.STATE_READY) {
                return;
            }
            if (playWhenReady) {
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

        @Override
        public void onSeekProcessed() {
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

        castController = new VideoCastController(this);
        castController.addListener(castListener);

        initializePlayer();
//        initPlayer();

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
        player = ExoPlayerFactory.newSimpleInstance(context);
        player.addListener(playerEventListener);
        playerView.setPlayer(player);

        try {
            Uri videoUri;
            if (videoData.getPath() != null && videoData.getPath().contains("content://")) {
                videoUri = Uri.parse(videoData.getPath());
            } else {
                videoUri = Uri.fromFile(new File(videoData.getPath()));
            }

            MediaSource mediaSource =
                    new ExtractorMediaSource.Factory(
                            new DefaultDataSourceFactory(
                                    context,
                                    Util.getUserAgent(context, "Gallery3D")
                            )
                    ).createMediaSource(videoUri);

            if (player != null) {
                player.prepare(mediaSource);
                player.setPlayWhenReady(true);
            }

        } catch (Exception e) {
            e.printStackTrace();
        }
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
        if (castController != null) {
            castController.removeListener(castListener);
            castController.disconnect();
            castController.release();
            castController = null;
        }
        if (player != null) {
            player.removeListener(playerEventListener);
            player.release();
        }
        player = null;
    }
}
