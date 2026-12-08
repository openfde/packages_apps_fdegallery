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
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * High level DLNA cast controller.
 *
 * <p>Performs SSDP discovery, enriches found devices from their UPnP descriptions,
 * runs the {@link DlnaHttpServer} that broadcasts the current video, and drives a
 * renderer through SOAP AVTransport (and optionally RenderingControl) actions.</p>
 *
 * <p>All UI-facing callbacks are delivered on the main thread. Network work runs on
 * a dedicated single-thread executor.</p>
 */
public class VideoCastController {

    private static final String TAG = "VideoCastController";
    private static final String AV_SERVICE = "urn:schemas-upnp-org:service:AVTransport:1";
    private static final String RC_SERVICE = "urn:schemas-upnp-org:service:RenderingControl:1";
    private static final String RESCAN_PERIOD_MS = "6000";

    public enum State { IDLE, SCANNING, CONNECTING, CONNECTED, FAILED }

    public interface Listener {
        /** Discovery found/updated/replaced the device list. Called on main thread. */
        void onDevicesChanged(List<DlnaDevice> devices);

        /** A discovery round finished. Called on main thread. */
        void onScanFinished();

        /** Cast state changed. Called on main thread. */
        void onStateChanged(State state, DlnaDevice device, String message);
    }

    private final Context appContext;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, DlnaDevice> deviceMap = new HashMap<>();
    private final List<Listener> listeners = new ArrayList<>(2);
    private final SsdpDiscovery discovery;
    private final AtomicBoolean scanning = new AtomicBoolean(false);

    private volatile State state = State.IDLE;
    private volatile DlnaDevice connectedDevice;
    private volatile DlnaDevice connectingDevice;
    private volatile DlnaHttpServer mediaServer;
    private volatile String mediaTitle;
    private volatile String mediaMime;

    public VideoCastController(Context context) {
        appContext = context.getApplicationContext();
        discovery = new SsdpDiscovery(new SsdpDiscovery.Listener() {
            @Override
            public void onDeviceFound(String location, String usn, String st) {
                enrichDevice(location, usn, st);
            }

            @Override
            public void onScanStopped() {
                main.post(() -> {
                    scanning.set(false);
                    for (Listener l : snapshotListeners()) {
                        l.onScanFinished();
                    }
                });
            }
        }, Long.parseLong(RESCAN_PERIOD_MS));
    }

    // ---------------------------------------------------------------------
    // Listener management
    // ---------------------------------------------------------------------

    public void addListener(Listener listener) {
        synchronized (listeners) {
            if (!listeners.contains(listener)) {
                listeners.add(listener);
            }
        }
    }

    public void removeListener(Listener listener) {
        synchronized (listeners) {
            listeners.remove(listener);
        }
    }

    private List<Listener> snapshotListeners() {
        synchronized (listeners) {
            return new ArrayList<>(listeners);
        }
    }

    private void notifyDevicesChanged() {
        List<DlnaDevice> copy = getDevices();
        for (Listener l : snapshotListeners()) {
            l.onDevicesChanged(copy);
        }
    }

    private void setState(State newState, DlnaDevice device, String message) {
        state = newState;
        for (Listener l : snapshotListeners()) {
            l.onStateChanged(newState, device, message);
        }
        if (newState == State.IDLE || newState == State.FAILED) {
            if (connectingDevice == null || connectingDevice.equals(device)) {
                connectingDevice = null;
            }
        }
    }

    // ---------------------------------------------------------------------
    // Discovery
    // ---------------------------------------------------------------------

    /** Starts (or resumes) device discovery. Results arrive through the listener. */
    public void startDeviceScan() {
        if (scanning.get()) {
            return;
        }
        scanning.set(true);
        deviceMap.clear();
        notifyDevicesChanged();
        setState(State.SCANNING, null, null);
        discovery.start();
    }

    public void stopDeviceScan() {
        discovery.stop();
    }

    public List<DlnaDevice> getDevices() {
        synchronized (deviceMap) {
            List<DlnaDevice> list = new ArrayList<>(deviceMap.values());
            Collections.sort(list, (a, b) -> String.CASE_INSENSITIVE_ORDER.compare(
                    a.getFriendlyName(), b.getFriendlyName()));
            return list;
        }
    }

    private void enrichDevice(String location, String usn, String st) {
        worker.execute(() -> {
            DlnaDevice device = DeviceDescriptionParser.parse(location, usn, st);
            if (device == null || !device.isPlayable()) {
                return;
            }
            String key = (device.getUdn() != null && !device.getUdn().isEmpty())
                    ? device.getUdn() : device.getLocation();
            boolean changed;
            synchronized (deviceMap) {
                for (DlnaDevice existing : deviceMap.values()) {
                    // One entry per description URL; re-announcements are ignored.
                    if (existing.getLocation().equals(device.getLocation())) {
                        return;
                    }
                }
                changed = !deviceMap.containsKey(key);
                if (changed) {
                    deviceMap.put(key, device);
                }
            }
            if (changed) {
                main.post(this::notifyDevicesChanged);
            }
        });
    }

    // ---------------------------------------------------------------------
    // Casting
    // ---------------------------------------------------------------------

    /**
     * Pushes playback of a local video to the given renderer.
     *
     * @param device      target renderer
     * @param filePath    absolute local file path (or {@code null} when using contentUri)
     * @param contentUri  {@code content://} uri (or {@code null} when using filePath)
     * @param title       media title for the renderer UI
     * @param mime        mime type, e.g. {@code video/mp4}
     * @param durationMs  video duration in milliseconds (0 if unknown)
     */
    public void cast(DlnaDevice device, String filePath, Uri contentUri, String title,
                     String mime, long durationMs) {
        if (device == null) {
            return;
        }
        final String m = (mime == null || mime.isEmpty()) ? "video/mp4" : mime;
        // If we were already casting to another renderer, stop it first (executed
        // before the new cast on the same worker queue) so it does not keep playing.
        final DlnaDevice previous = connectedDevice;
        connectingDevice = device;
        connectedDevice = null;
        setState(State.CONNECTING, device, null);
        if (previous != null && previous.getAvControlUrl() != null
                && !previous.getAvControlUrl().isEmpty()) {
            worker.execute(() -> stopDeviceOnWorker(previous));
        }
        worker.execute(() -> doCast(device, filePath, contentUri, title, m, durationMs));
    }

    private void stopDeviceOnWorker(DlnaDevice device) {
        if (device == null || device.getAvControlUrl() == null
                || device.getAvControlUrl().isEmpty()) {
            return;
        }
        try {
            UpnpSoapClient.invoke(device.getAvControlUrl(), device.getAvServiceType(),
                    "Stop", new String[]{"InstanceID"}, new String[]{"0"});
        } catch (Exception e) {
            Log.w(TAG, "stop previous device failed: " + e.getMessage());
        }
    }

    private void doCast(DlnaDevice device, String filePath, Uri contentUri,
                        String title, String mime, long durationMs) {
        try {
            DlnaHttpServer oldServer = mediaServer;
            if (oldServer != null) {
                oldServer.stop();
            }
            DlnaHttpServer server = new DlnaHttpServer(appContext, filePath, contentUri, mime);
            server.start();
            mediaServer = server;

            String ip = getLocalIpAddress();
            if (ip == null) {
                server.stop();
                mediaServer = null;
                reportFail(device, "无法获取本机网络地址，请检查网络连接");
                return;
            }
            String url = server.getUrl(ip);
            String didl = buildDidl(title, url, mime, durationMs);

            UpnpSoapClient.invoke(device.getAvControlUrl(), device.getAvServiceType(),
                    "SetAVTransportURI",
                    new String[]{"InstanceID", "CurrentURI", "CurrentURIMetaData"},
                    new String[]{"0", url, didl});
            UpnpSoapClient.invoke(device.getAvControlUrl(), device.getAvServiceType(),
                    "Play", new String[]{"InstanceID", "Speed"}, new String[]{"0", "1"});

            connectedDevice = device;
            connectingDevice = null;
            mediaTitle = title;
            mediaMime = mime;
            main.post(() -> setState(State.CONNECTED, device, null));
        } catch (Exception e) {
            Log.w(TAG, "cast failed", e);
            reportFail(device, e.getMessage());
        }
    }

    private void reportFail(DlnaDevice device, String message) {
        closeServerQuietly();
        main.post(() -> setState(State.FAILED, device, message));
    }

    // ---------------------------------------------------------------------
    // Transport control (called from local player event sync)
    // ---------------------------------------------------------------------

    public void play() {
        sendAv("Play", new String[]{"InstanceID", "Speed"}, new String[]{"0", "1"});
    }

    public void pause() {
        sendAv("Pause", new String[]{"InstanceID"}, new String[]{"0"});
    }

    public void stop() {
        sendAv("Stop", new String[]{"InstanceID"}, new String[]{"0"});
    }

    public void next() {
        sendAv("Next", new String[]{"InstanceID"}, new String[]{"0"});
    }

    public void previous() {
        sendAv("Previous", new String[]{"InstanceID"}, new String[]{"0"});
    }

    public void seekTo(long positionMs) {
        if (!isCasting()) {
            return;
        }
        String target = formatTime(positionMs);
        sendAv("Seek", new String[]{"InstanceID", "Unit", "Target"},
                new String[]{"0", "REL_TIME", target});
    }

    private void sendAv(String action, String[] names, String[] values) {
        final DlnaDevice device = connectedDevice;
        if (device == null || device.getAvControlUrl().isEmpty()) {
            return;
        }
        worker.execute(() -> {
            try {
                UpnpSoapClient.invoke(device.getAvControlUrl(), device.getAvServiceType(),
                        action, names, values);
            } catch (Exception e) {
                Log.w(TAG, action + " failed: " + e.getMessage());
            }
        });
    }

    // ---------------------------------------------------------------------
    // RenderingControl (volume), best-effort
    // ---------------------------------------------------------------------

    public boolean supportsVolume() {
        DlnaDevice d = connectedDevice;
        return d != null && d.getRenderingControlUrl() != null
                && !d.getRenderingControlUrl().isEmpty();
    }

    public interface VolumeCallback {
        void onVolume(int value); // 0..100, -1 on failure
    }

    public void getVolume(VolumeCallback callback) {
        final DlnaDevice device = connectedDevice;
        if (device == null || device.getRenderingControlUrl().isEmpty()) {
            if (callback != null) {
                callback.onVolume(-1);
            }
            return;
        }
        worker.execute(() -> {
            int vol = -1;
            try {
                Map<String, String> r = UpnpSoapClient.invoke(device.getRenderingControlUrl(),
                        device.getRenderingControlServiceType(), "GetVolume",
                        new String[]{"InstanceID", "Channel"}, new String[]{"0", "Master"});
                String s = r.get("CurrentVolume");
                if (s != null) {
                    try {
                        vol = Integer.parseInt(s.trim());
                    } catch (NumberFormatException ignore) {
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "GetVolume failed: " + e.getMessage());
            }
            final int v = vol;
            main.post(() -> {
                if (callback != null) {
                    callback.onVolume(v);
                }
            });
        });
    }

    public void setVolume(int volume) {
        final DlnaDevice device = connectedDevice;
        if (device == null || device.getRenderingControlUrl().isEmpty()) {
            return;
        }
        int v = Math.max(0, Math.min(100, volume));
        worker.execute(() -> {
            try {
                UpnpSoapClient.invoke(device.getRenderingControlUrl(),
                        device.getRenderingControlServiceType(), "SetVolume",
                        new String[]{"InstanceID", "Channel", "DesiredVolume"},
                        new String[]{"0", "Master", String.valueOf(v)});
            } catch (Exception e) {
                Log.w(TAG, "SetVolume failed: " + e.getMessage());
            }
        });
    }

    // ---------------------------------------------------------------------
    // Tear-down
    // ---------------------------------------------------------------------

    /** Stops TV playback and releases the local media server. */
    public void disconnect() {
        final DlnaDevice device = connectedDevice;
        connectedDevice = null;
        connectingDevice = null;
        if (device != null && !device.getAvControlUrl().isEmpty()) {
            worker.execute(() -> {
                try {
                    UpnpSoapClient.invoke(device.getAvControlUrl(), device.getAvServiceType(),
                            "Stop", new String[]{"InstanceID"}, new String[]{"0"});
                } catch (Exception e) {
                    Log.w(TAG, "Stop failed: " + e.getMessage());
                } finally {
                    closeServerQuietly();
                }
            });
        } else {
            worker.execute(this::closeServerQuietly);
        }
        setState(State.IDLE, null, null);
    }

    private void closeServerQuietly() {
        DlnaHttpServer server = mediaServer;
        mediaServer = null;
        if (server != null) {
            server.stop();
        }
    }

    /**
     * Releases all resources. Should be called from the Activity's onDestroy so no
     * worker thread outlives the UI.
     */
    public void release() {
        discovery.stop();
        worker.execute(this::closeServerQuietly);
    }

    // ---------------------------------------------------------------------
    // Queries
    // ---------------------------------------------------------------------

    public boolean isScanning() {
        return scanning.get();
    }

    public boolean isCasting() {
        return state == State.CONNECTED || state == State.CONNECTING;
    }

    public boolean isConnected() {
        return state == State.CONNECTED;
    }

    public State getState() {
        return state;
    }

    public DlnaDevice getConnectedDevice() {
        return connectedDevice;
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private static String buildDidl(String title, String url, String mime, long durationMs) {
        String safeTitle = escape(title == null || title.isEmpty() ? "Video" : title);
        String cls = (mime != null && mime.startsWith("audio/"))
                ? "object.item.audioItem" : "object.item.videoItem";
        String protocolInfo = "http-get:*:" + (mime == null ? "video/mp4" : mime)
                + ":DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS="
                + "01700000000000000000000000000000";
        String duration = "";
        if (durationMs > 0) {
            duration = " duration=\"" + formatTime(durationMs) + "\"";
        }
        return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" "
                + "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" "
                + "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" "
                + "xmlns:dlna=\"urn:schemas-dlna-org:metadata-1-0/\">"
                + "<item id=\"0\" parentID=\"-1\" restricted=\"1\">"
                + "<dc:title>" + safeTitle + "</dc:title>"
                + "<upnp:class>" + cls + "</upnp:class>"
                + "<res protocolInfo=\"" + protocolInfo + "\"" + duration + ">"
                + url + "</res>"
                + "</item></DIDL-Lite>";
    }

    public static String formatTime(long ms) {
        long totalSeconds = Math.max(0, ms / 1000);
        long h = totalSeconds / 3600;
        long m = (totalSeconds % 3600) / 60;
        long s = totalSeconds % 60;
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, s);
    }

    static String escape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    /** Best-effort lookup of the machine's LAN IPv4 address. */
    public static String getLocalIpAddress() {
        List<String> privateCandidates = new ArrayList<>();
        List<String> fallback = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces == null) {
                return null;
            }
            while (interfaces.hasMoreElements()) {
                NetworkInterface ni = interfaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                String name = ni.getName().toLowerCase(Locale.US);
                Enumeration<InetAddress> addresses = ni.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress address = addresses.nextElement();
                    if (address.isLoopbackAddress() || !(address instanceof Inet4Address)) {
                        continue;
                    }
                    String host = address.getHostAddress();
                    if (host == null || host.startsWith("127.")) {
                        continue;
                    }
                    boolean rfc1918 = host.startsWith("10.")
                            || host.startsWith("192.168.")
                            || (host.startsWith("172.") && isPrivate172(host));
                    if (name.startsWith("wlan")) {
                        return host;
                    }
                    if (rfc1918 && (name.startsWith("eth") || name.startsWith("en")
                            || name.startsWith("usb") || name.startsWith("wlan"))) {
                        privateCandidates.add(host);
                    } else if (rfc1918) {
                        fallback.add(host);
                    }
                }
            }
        } catch (SocketException e) {
            Log.w(TAG, "getLocalIpAddress failed", e);
        }
        if (!privateCandidates.isEmpty()) {
            return privateCandidates.get(0);
        }
        return fallback.isEmpty() ? null : fallback.get(0);
    }

    private static boolean isPrivate172(String host) {
        int dot = host.indexOf('.');
        if (dot < 0) {
            return false;
        }
        String second = host.substring(0, dot); // "172"
        String third;
        int dot2 = host.indexOf('.', dot + 1);
        if (dot2 < 0) {
            return false;
        }
        third = host.substring(dot + 1, dot2);
        try {
            int b = Integer.parseInt(second);
            int c = Integer.parseInt(third);
            return b == 172 && c >= 16 && c <= 31;
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
