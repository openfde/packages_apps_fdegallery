/*
 * Copyright (C) 2026 The OpenFDE Project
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
package com.fde.gallery3d.ui.dlna;

import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.fde.gallery3d.ui.VideoPlayActivity;
import com.fde.gallery3d.ui.bean.Multimedia;
import com.fde.gallery3d.ui.common.Constant;

import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Coordinator of the DLNA / UPnP <b>Digital Media Renderer</b> (接收端): FdeGallery
 * advertises itself on the LAN so that any other DLNA capable video app can cast
 * a video into it. The pushed URI is then played in a brand new
 * {@link VideoPlayActivity} window, and the remote controller keeps full
 * transport control (play / pause / seek / stop / volume) through SOAP actions.
 *
 * <p>All playback-state mutation happens on the main thread; the HTTP/SSDP
 * worker threads only feed commands into it and read volatile state for
 * {@code GetPositionInfo} / {@code GetTransportInfo} replies.</p>
 */
public final class DlnaRendererManager {

    private static final String TAG = "DlnaRendererManager";

    public static final String AV_SERVICE = "urn:schemas-upnp-org:service:AVTransport:1";
    public static final String RC_SERVICE = "urn:schemas-upnp-org:service:RenderingControl:1";
    public static final String CM_SERVICE = "urn:schemas-upnp-org:service:ConnectionManager:1";

    // UPnP AVTransport states.
    public static final String STATE_STOPPED = "STOPPED";
    public static final String STATE_PLAYING = "PLAYING";
    public static final String STATE_PAUSED = "PAUSED_PLAYBACK";
    public static final String STATE_TRANSITIONING = "TRANSITIONING";
    public static final String STATE_NO_MEDIA = "NO_MEDIA_PRESENT";

    /** Bridge the renderer uses to drive the currently active {@link VideoPlayActivity}. */
    public interface RendererPlayer {
        void remotePlay();

        void remotePause();

        void remoteStop();

        void remoteSeekTo(long positionMs);

        void remoteSetVolume(float volume); // 0..1

        long getPositionMs();
    }

    /** SOAP error thrown by {@link #executeAction}; rendered as an UPnPError fault. */
    public static final class SoapFault extends Exception {
        final int code;

        SoapFault(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    private static volatile DlnaRendererManager sInstance;

    private final Context appContext;
    private final Handler main = new Handler(Looper.getMainLooper());

    private final String uuid;

    private DlnaRendererHttpServer httpServer;
    private SsdpAdvertiser advertiser;
    private WifiManager.MulticastLock multicastLock;

    // Playback state (written on main thread, read from worker threads).
    private volatile String transportState = STATE_NO_MEDIA;
    private volatile String currentUri;
    private volatile String currentMetadata;
    private volatile String currentTitle;
    private volatile long durationMs;
    private volatile long positionMs;
    private volatile boolean mediaPresent;
    private volatile int volume = 70;
    private volatile boolean mute;

    // Session bookkeeping.
    private volatile long sessionId;      // bumped on every SetAVTransportURI
    private volatile long lastSessionId = -1; // session already handed to a player

    private WeakReference<RendererPlayer> playerRef = new WeakReference<>(null);

    private final Runnable positionTicker = new Runnable() {
        @Override
        public void run() {
            RendererPlayer p = playerRef.get();
            if (STATE_PLAYING.equals(transportState) && p != null) {
                try {
                    positionMs = p.getPositionMs();
                } catch (Exception ignore) {
                }
            }
            main.postDelayed(this, 500L);
        }
    };

    private DlnaRendererManager(Context context) {
        appContext = context.getApplicationContext();
        uuid = "uuid:" + UUID.randomUUID();
        main.postDelayed(positionTicker, 500L);
    }

    public static DlnaRendererManager get(Context context) {
        if (sInstance == null) {
            synchronized (DlnaRendererManager.class) {
                if (sInstance == null) {
                    sInstance = new DlnaRendererManager(context.getApplicationContext());
                }
            }
        }
        return sInstance;
    }

    // ---------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------

    /** Starts the HTTP control server + SSDP advertisement (idempotent). */
    public synchronized void start() {
        if (httpServer != null) {
            return;
        }
        try {
            httpServer = new DlnaRendererHttpServer(this);
            httpServer.start();
        } catch (Exception e) {
            Log.e(TAG, "http server start failed", e);
            httpServer = null;
            return;
        }
        advertiser = new SsdpAdvertiser(this);
        advertiser.start();
        acquireMulticastLock();
        Log.i(TAG, "DMR started on port " + getHttpPort() + " uuid " + uuid);
    }

    /** Stops the server + advertisement. */
    public synchronized void stop() {
        if (advertiser != null) {
            advertiser.stop();
            advertiser = null;
        }
        if (httpServer != null) {
            httpServer.stop();
            httpServer = null;
        }
        releaseMulticastLock();
    }

    public boolean isStarted() {
        return httpServer != null;
    }

    public String getUuid() {
        return uuid;
    }

    public int getHttpPort() {
        DlnaRendererHttpServer s = httpServer;
        return s != null ? s.getPort() : -1;
    }

    /** LAN IPv4 address used in LOCATION / description URLs (recomputed each call). */
    public String getLanIp() {
        return VideoCastController.getLocalIpAddress();
    }

    public String getDescriptionUrl() {
        String ip = getLanIp();
        if (ip == null || getHttpPort() < 0) {
            return null;
        }
        return "http://" + ip + ":" + getHttpPort() + "/DMR-Description.xml";
    }

    private void acquireMulticastLock() {
        try {
            WifiManager wm = (WifiManager) appContext.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                multicastLock = wm.createMulticastLock("FdeGallery-DMR");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (Exception e) {
            Log.w(TAG, "multicast lock failed", e);
        }
    }

    private void releaseMulticastLock() {
        if (multicastLock != null) {
            try {
                multicastLock.release();
            } catch (Exception ignore) {
            }
            multicastLock = null;
        }
    }

    // ---------------------------------------------------------------------
    // Player binding (called by VideoPlayActivity)
    // ---------------------------------------------------------------------

    /**
     * The {@link VideoPlayActivity} showing an incoming DLNA stream registers
     * itself here. {@code uri} is the path this window is actually playing, used
     * to detect whether the upnp session still matches this window.
     */
    public void attachPlayer(RendererPlayer player, String uri) {
        main.post(() -> {
            boolean sameSession = uri != null && uri.equals(currentUri);
            if (sameSession) {
                lastSessionId = sessionId;
            }
            playerRef = new WeakReference<>(player);
            if (sameSession) {
                // Apply the transport state the controller currently expects.
                if (STATE_PLAYING.equals(transportState)) {
                    player.remotePlay();
                } else {
                    player.remotePause();
                }
            }
        });
    }

    public void clearActivePlayer(RendererPlayer player) {
        main.post(() -> {
            if (playerRef.get() == player) {
                playerRef = new WeakReference<>(null);
            }
        });
    }

    // ---------------------------------------------------------------------
    // Inbound SOAP actions (worker threads; state tweaked on main thread)
    // ---------------------------------------------------------------------

    /** Maps a SOAP action to its response arguments. Throws SoapFault on invalid args. */
    public Map<String, String> executeAction(String service, String action,
                                             Map<String, String> args) throws SoapFault {
        if (AV_SERVICE.equals(service)) {
            return executeAvTransport(action, args);
        } else if (RC_SERVICE.equals(service)) {
            return executeRenderingControl(action, args);
        } else if (CM_SERVICE.equals(service)) {
            return executeConnectionManager(action, args);
        }
        throw new SoapFault(401, "Invalid Action");
    }

    private Map<String, String> executeAvTransport(String action, Map<String, String> args)
            throws SoapFault {
        Map<String, String> out = new HashMap<>();
        switch (action) {
            case "SetAVTransportURI":
                main.post(() -> {
                    sessionId++;
//                    currentUri = clean(args.get("CurrentURI"));
                    currentUri = clean(unescapeXml(args.get("CurrentURI")));
                    currentMetadata = args.get("CurrentURIMetaData");
                    currentTitle = extractTitle(currentMetadata);
                    mediaPresent = currentUri != null && !currentUri.isEmpty();
                    durationMs = 0;
                    positionMs = 0;
                    transportState = mediaPresent ? STATE_STOPPED : STATE_NO_MEDIA;
                    stopActivePlayerQuietly();
                    Log.i(TAG, "SetAVTransportURI: " + currentUri + " title=" + currentTitle);
                });
                return out;
            case "Play": {
                ensureInstanceId(args);
                main.post(() -> {
                    if (!mediaPresent) {
                        return;
                    }
                    ensureSession();
                    transportState = STATE_PLAYING;
                    try {
                        RendererPlayer p = playerRef.get();
                        if (p != null) {
                            p.remotePlay();
                        }
                    } catch (Exception e) {
                        Log.w(TAG, "remote play failed", e);
                    }
                });
                return out;
            }
            case "Pause":
                ensureInstanceId(args);
                main.post(() -> {
                    transportState = STATE_PAUSED;
                    RendererPlayer p = playerRef.get();
                    if (p != null) {
                        try {
                            p.remotePause();
                        } catch (Exception e) {
                            Log.w(TAG, "remote pause failed", e);
                        }
                    }
                });
                return out;
            case "Stop":
                ensureInstanceId(args);
                main.post(() -> {
                    transportState = STATE_STOPPED;
                    positionMs = 0;
                    RendererPlayer p = playerRef.get();
                    if (p != null) {
                        try {
                            p.remoteStop();
                        } catch (Exception e) {
                            Log.w(TAG, "remote stop failed", e);
                        }
                    }
                });
                return out;
            case "Seek":
                ensureInstanceId(args);
                main.post(() -> {
                    long ms = parseHms(args.get("Target"));
                    if (ms >= 0) {
                        positionMs = ms;
                    }
                    RendererPlayer p = playerRef.get();
                    if (ms >= 0 && p != null) {
                        try {
                            p.remoteSeekTo(ms);
                        } catch (Exception e) {
                            Log.w(TAG, "remote seek failed", e);
                        }
                    }
                });
                return out;
            case "SetPlayMode": {
                ensureInstanceId(args);
                return out;
            }
            case "GetTransportInfo":
                out.put("CurrentTransportState", effectiveState());
                out.put("CurrentTransportStatus", "OK");
                out.put("CurrentSpeed", "1");
                return out;
            case "GetPositionInfo":
                out.put("Track", "0");
                out.put("TrackDuration", formatTime(Math.max(0, durationMs)));
                out.put("TrackMetaData", currentMetadata == null ? "" : currentMetadata);
                out.put("TrackURI", currentUri == null ? "" : currentUri);
                out.put("RelTime", formatTime(Math.max(0, positionMs)));
                out.put("AbsTime", formatTime(Math.max(0, positionMs)));
                out.put("RelCount", "2147483647");
                out.put("AbsCount", "2147483647");
                return out;
            case "GetTransportSettings":
                out.put("PlayMode", "NORMAL");
                out.put("RecQualityMode", "EP");
                return out;
            case "GetMediaInfo":
                out.put("NumberOfTracks", mediaPresent ? "1" : "0");
                out.put("CurrentTrack", "0");
                out.put("MediaDuration", formatTime(Math.max(0, durationMs)));
                out.put("CurrentURIMetaData", currentMetadata == null ? "" : currentMetadata);
                out.put("CurrentURI", currentUri == null ? "" : currentUri);
                out.put("NextURI", "");
                out.put("NextURIMetaData", "");
                out.put("PlayMedium", "NETWORK");
                out.put("RecordMedium", "NOT_IMPLEMENTED");
                out.put("WriteStatus", "NOT_IMPLEMENTED");
                return out;
            case "GetDeviceCapabilities":
                out.put("PlayMedia", "NETWORK");
                out.put("RecMedia", "NOT_IMPLEMENTED");
                out.put("RecQualityModes", "EP");
                return out;
            case "SetNextAVTransportURI":
                // Not supported: clear next URI.
                return out;
            default:
                throw new SoapFault(501, "Action Failed");
        }
    }

    private Map<String, String> executeRenderingControl(String action, Map<String, String> args)
            throws SoapFault {
        Map<String, String> out = new HashMap<>();
        switch (action) {
            case "GetVolume":
                requireChannel(args);
                out.put("CurrentVolume", String.valueOf(volume));
                return out;
            case "SetVolume": {
                requireChannel(args);
                int v;
                try {
                    v = Integer.parseInt(args.get("DesiredVolume").trim());
                } catch (RuntimeException e) {
                    throw new SoapFault(402, "Invalid Args");
                }
                final int clamped = Math.max(0, Math.min(100, v));
                volume = clamped;
                main.post(() -> {
                    RendererPlayer p = playerRef.get();
                    if (p != null) {
                        try {
                            p.remoteSetVolume(clamped / 100f);
                        } catch (Exception e) {
                            Log.w(TAG, "remote setVolume failed", e);
                        }
                    }
                });
                return out;
            }
            case "GetMute":
                requireChannel(args);
                out.put("CurrentMute", mute ? "1" : "0");
                return out;
            case "SetMute": {
                requireChannel(args);
                String d = args.get("DesiredMute");
                mute = "1".equals(d) || "true".equalsIgnoreCase(d);
                return out;
            }
            case "GetPresets":
                out.put("CurrentPresetNameList", "");
                return out;
            default:
                throw new SoapFault(501, "Action Failed");
        }
    }

    private Map<String, String> executeConnectionManager(String action, Map<String, String> args)
            throws SoapFault {
        Map<String, String> out = new HashMap<>();
        switch (action) {
            case "GetProtocolInfo":
                out.put("Source", "");
                out.put("Sink",
                        "http-get:*:video/*:*," +
                        "http-get:*:audio/*:*," +
                        "http-get:*:image/*:*");
                return out;
            case "GetCurrentConnectionIDs":
                out.put("ConnectionIDs", "0");
                return out;
            case "GetCurrentConnectionInfo":
                out.put("RcsID", "0");
                out.put("AVTransportID", "0");
                out.put("ProtocolInfo",
                        "http-get:*:video/mp4:DLNA.ORG_OP=01;DLNA.ORG_CI=0;"
                                + "DLNA.ORG_FLAGS=01700000000000000000000000000000");
                out.put("PeerConnectionManager", "");
                out.put("PeerConnectionID", "-1");
                out.put("Direction", "Input");
                out.put("Status", "OK");
                return out;
            default:
                throw new SoapFault(501, "Action Failed");
        }
    }

    private void ensureInstanceId(Map<String, String> args) throws SoapFault {
        // Only instance 0 is supported.
        String id = args.get("InstanceID");
        if (id != null && !id.trim().isEmpty() && !"0".equals(id.trim())) {
            throw new SoapFault(718, "Invalid InstanceID");
        }
    }

    private void requireChannel(Map<String, String> args) throws SoapFault {
        String ch = args.get("Channel");
        if (ch != null && !"Master".equalsIgnoreCase(ch.trim())) {
            throw new SoapFault(702, "Invalid Channel");
        }
    }

    // ---------------------------------------------------------------------
    // Session / window management
    // ---------------------------------------------------------------------

    /**
     * Ensures a player window is running for the current upnp session. If no
     * window is bound, or the bound window belongs to an older session, a new
     * {@link VideoPlayActivity} is launched in its own window.
     */
    private void ensureSession() {
        RendererPlayer p = playerRef.get();
        boolean stale = lastSessionId != sessionId;
        if (p != null && !stale) {
            return;
        }
        if (p != null) {
            stopActivePlayerQuietly();
        }
        lastSessionId = sessionId;
        String uri = currentUri;
        if (uri == null || uri.isEmpty()) {
            return;
        }
        launch(new Multimedia());
    }

    private void launch(Multimedia media) {
        String uri = currentUri;
        if (uri == null || uri.isEmpty()) {
            return;
        }
        media.setPath(uri);
        media.setTitle(currentTitle == null ? "" : currentTitle);
        media.setMediaType(Constant.MEDIA_VIDEO);
        Intent intent = new Intent(appContext, VideoPlayActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        intent.putExtra(VideoPlayActivity.EXTRA_DLNA_RENDERER, true);
        intent.putExtra("video_data", media);
        try {
            appContext.startActivity(intent);
        } catch (Exception e) {
            Log.w(TAG, "launch renderer window failed", e);
        }
    }

    private void stopActivePlayerQuietly() {
        RendererPlayer p = playerRef.get();
        if (p != null) {
            try {
                p.remoteStop();
            } catch (Exception ignore) {
            }
        }
    }

    // ---------------------------------------------------------------------
    // Player -> renderer state feedback (called from VideoPlayActivity)
    // ---------------------------------------------------------------------

    public void reportPlayerState(boolean playWhenReady) {
        main.post(() -> {
            if (STATE_STOPPED.equals(transportState) && !playWhenReady) {
                return;
            }
            transportState = playWhenReady ? STATE_PLAYING : STATE_PAUSED;
        });
    }

    public void reportDuration(long duration) {
        if (duration > 0) {
            durationMs = duration;
        }
    }

    public void reportSeekPosition(long ms) {
        positionMs = Math.max(0, ms);
    }

    public void reportEnded() {
        main.post(() -> {
            transportState = STATE_STOPPED;
            positionMs = durationMs;
        });
    }

    // ---------------------------------------------------------------------
    // Read access for SOAP replies
    // ---------------------------------------------------------------------

    public String getTransportState() {
        return effectiveState();
    }

    public long getPositionMs() {
        return positionMs;
    }

    public long getDurationMs() {
        return durationMs;
    }

    public String getCurrentUri() {
        return currentUri;
    }

    public String getCurrentTitle() {
        return currentTitle;
    }

    private String effectiveState() {
        return mediaPresent ? transportState : STATE_NO_MEDIA;
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    static String clean(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    static String extractTitle(String metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return null;
        }
        Matcher m = TITLE_RE.matcher(metadata);
        if (m.find()) {
            String t = unescapeXml(m.group(1)).trim();
            return t.isEmpty() ? null : t;
        }
        return null;
    }

    private static final Pattern TITLE_RE =
            Pattern.compile("<[^:>]*:?title[^>]*>(.*?)</[^>]*:?title\\s*>", Pattern.DOTALL);

    static String unescapeXml(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&amp;", "&");
    }

    static long parseHms(String s) {
        if (s == null) {
            return -1;
        }
        String t = s.trim();
        if (t.isEmpty()) {
            return -1;
        }
        String[] parts = t.split(":");
        double sec = 0;
        try {
            for (String seg : parts) {
                sec = sec * 60 + Double.parseDouble(seg);
            }
        } catch (NumberFormatException e) {
            return -1;
        }
        return (long) (sec * 1000);
    }

    static String formatTime(long ms) {
        long totalSeconds = Math.max(0, ms / 1000);
        long h = totalSeconds / 3600;
        long m = (totalSeconds % 3600) / 60;
        long s = totalSeconds % 60;
        return String.format(java.util.Locale.US, "%02d:%02d:%02d", h, m, s);
    }
}
