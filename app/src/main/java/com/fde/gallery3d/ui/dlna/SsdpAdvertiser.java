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

import android.util.Log;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * SSDP layer of the DLNA renderer: joins the well-known multicast group, answers
 * {@code M-SEARCH} queries with a unicast 200 OK advertisement, and periodically
 * announces {@code ssdp:alive} / {@code ssdp:byebye} so DLNA controllers on the
 * LAN discover FdeGallery as a Media Renderer.
 */
final class SsdpAdvertiser {

    private static final String TAG = "SsdpAdvertiser";
    private static final String HOST = "239.255.255.250";
    private static final int PORT = 1900;
    private static final long ALIVE_PERIOD_MS = 30_000L;

    private static final String DEVICE_TYPE = "urn:schemas-upnp-org:device:MediaRenderer:1";
    private static final String ROOT_DEVICE = "upnp:rootdevice";

    private final DlnaRendererManager manager;
    private final AtomicBoolean running = new AtomicBoolean(false);

    private MulticastSocket listener;
    private DatagramSocket unicast;
    private Thread listenThread;
    private Thread notifyThread;

    SsdpAdvertiser(DlnaRendererManager manager) {
        this.manager = manager;
    }

    void start() {
        if (running.getAndSet(true)) {
            return;
        }
        try {
            unicast = new DatagramSocket();
        } catch (SocketException e) {
            Log.w(TAG, "unicast socket failed: " + e.getMessage());
        }
        listenThread = new Thread(this::listenLoop, "ssdp-renderer-listen");
        listenThread.start();
        notifyThread = new Thread(this::notifyLoop, "ssdp-renderer-notify");
        notifyThread.start();
    }

    void stop() {
        running.set(false);
        closeQuietly(listener);
        if (unicast != null) {
            try {
                unicast.close();
            } catch (Exception ignore) {
            }
        }
        Thread t = listenThread;
        if (t != null) {
            t.interrupt();
        }
        t = notifyThread;
        if (t != null) {
            t.interrupt();
        }
    }

    // ---------------------------------------------------------------------
    // M-SEARCH responder
    // ---------------------------------------------------------------------

    private void listenLoop() {
        try {
            MulticastSocket ms = new MulticastSocket(null);
            ms.setReuseAddress(true);
            ms.bind(new InetSocketAddress(PORT));
            ms.setTimeToLive(4);
            listener = ms;
            joinGroups(ms);
            ms.setSoTimeout(1000);

            byte[] buf = new byte[4096];
            while (running.get()) {
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                try {
                    ms.receive(packet);
                } catch (SocketTimeoutException e) {
                    continue;
                }
                String message = new String(packet.getData(), 0, packet.getLength(),
                        StandardCharsets.UTF_8);
                handleSearch(message, (InetSocketAddress) packet.getSocketAddress());
            }
        } catch (IOException e) {
            if (running.get()) {
                Log.w(TAG, "ssdp listener failed", e);
            }
        } finally {
            closeQuietly(listener);
        }
    }

    private void joinGroups(MulticastSocket ms) {
        try {
            InetAddress group = InetAddress.getByName(HOST);
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            if (nis == null) {
                return;
            }
            while (nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                try {
                    if (ni.isUp() && !ni.isLoopback() && ni.supportsMulticast()) {
                        ms.joinGroup(new InetSocketAddress(group, PORT), ni);
                    }
                } catch (IOException e) {
                    Log.w(TAG, "join " + ni.getName() + " failed: " + e.getMessage());
                }
            }
        } catch (IOException e) {
            Log.w(TAG, "joinGroups failed", e);
        }
    }

    private void handleSearch(String message, InetSocketAddress from) {
        if (!message.startsWith("M-SEARCH")) {
            return;
        }
        String st = null;
        for (String line : message.split("\r?\n")) {
            if (line.regionMatches(true, 0, "ST:", 0, 3)) {
                st = line.substring(3).trim();
                break;
            }
        }
        if (st == null || st.isEmpty()) {
            return;
        }
        for (String[] entry : collect(st)) {
            respond(from, entry[0], entry[1]);
        }
    }

    /** Returns [ST, USN] pairs the search target maps to. Empty when irrelevant. */
    private List<String[]> collect(String st) {
        List<String[]> out = new ArrayList<>();
        String uuid = manager.getUuid();
        if ("ssdp:all".equalsIgnoreCase(st)) {
            out.add(new String[]{ROOT_DEVICE, uuid + "::" + ROOT_DEVICE});
            out.add(new String[]{DEVICE_TYPE, uuid + "::" + DEVICE_TYPE});
            out.add(new String[]{uuid, uuid});
            out.add(new String[]{DlnaRendererManager.AV_SERVICE,
                    uuid + "::" + DlnaRendererManager.AV_SERVICE});
            out.add(new String[]{DlnaRendererManager.RC_SERVICE,
                    uuid + "::" + DlnaRendererManager.RC_SERVICE});
            out.add(new String[]{DlnaRendererManager.CM_SERVICE,
                    uuid + "::" + DlnaRendererManager.CM_SERVICE});
        } else if (st.equalsIgnoreCase(ROOT_DEVICE)) {
            out.add(new String[]{ROOT_DEVICE, uuid + "::" + ROOT_DEVICE});
        } else if (st.equalsIgnoreCase(DEVICE_TYPE)) {
            out.add(new String[]{DEVICE_TYPE, uuid + "::" + DEVICE_TYPE});
        } else if (st.equalsIgnoreCase(uuid)) {
            out.add(new String[]{uuid, uuid});
        } else if (st.equalsIgnoreCase(DlnaRendererManager.AV_SERVICE)) {
            out.add(new String[]{DlnaRendererManager.AV_SERVICE,
                    uuid + "::" + DlnaRendererManager.AV_SERVICE});
        } else if (st.equalsIgnoreCase(DlnaRendererManager.RC_SERVICE)) {
            out.add(new String[]{DlnaRendererManager.RC_SERVICE,
                    uuid + "::" + DlnaRendererManager.RC_SERVICE});
        } else if (st.equalsIgnoreCase(DlnaRendererManager.CM_SERVICE)) {
            out.add(new String[]{DlnaRendererManager.CM_SERVICE,
                    uuid + "::" + DlnaRendererManager.CM_SERVICE});
        }
        return out;
    }

    private void respond(InetSocketAddress to, String st, String usn) {
        String location = manager.getDescriptionUrl();
        if (location == null || unicast == null) {
            return;
        }
        String message = "HTTP/1.1 200 OK\r\n"
                + "CACHE-CONTROL: max-age=1800\r\n"
                + "DATE: " + httpDate() + "\r\n"
                + "EXT:\r\n"
                + "LOCATION: " + location + "\r\n"
                + "SERVER: " + serverString() + "\r\n"
                + "ST: " + st + "\r\n"
                + "USN: " + usn + "\r\n"
                + "\r\n";
        byte[] data = message.getBytes(StandardCharsets.UTF_8);
        try {
            unicast.send(new DatagramPacket(data, data.length, to));
        } catch (IOException e) {
            Log.w(TAG, "M-SEARCH response failed to " + to + ": " + e.getMessage());
        }
    }

    // ---------------------------------------------------------------------
    // ssdp:alive / byebye announcements
    // ---------------------------------------------------------------------

    private void notifyLoop() {
        InetAddress group;
        try {
            group = InetAddress.getByName(HOST);
        } catch (IOException e) {
            Log.w(TAG, "resolve group failed", e);
            return;
        }
        int bursts = 0;
        while (running.get()) {
            try {
                announce("ssdp:alive", group);
                bursts++;
                Thread.sleep(bursts < 3 ? 500L : ALIVE_PERIOD_MS);
            } catch (InterruptedException e) {
                break;
            }
        }
        announce("ssdp:byebye", group);
    }

    private void announce(String nts, InetAddress group) {
        String location = manager.getDescriptionUrl();
        if (location == null) {
            return;
        }
        String uuid = manager.getUuid();
        String[][] entries = {
                {ROOT_DEVICE, uuid + "::" + ROOT_DEVICE},
                {uuid, uuid},
                {DEVICE_TYPE, uuid + "::" + DEVICE_TYPE},
                {DlnaRendererManager.AV_SERVICE, uuid + "::" + DlnaRendererManager.AV_SERVICE},
                {DlnaRendererManager.RC_SERVICE, uuid + "::" + DlnaRendererManager.RC_SERVICE},
                {DlnaRendererManager.CM_SERVICE, uuid + "::" + DlnaRendererManager.CM_SERVICE},
        };
        for (String[] entry : entries) {
            String message = "NOTIFY * HTTP/1.1\r\n"
                    + "HOST: " + HOST + ":" + PORT + "\r\n"
                    + "CACHE-CONTROL: max-age=1800\r\n"
                    + "LOCATION: " + location + "\r\n"
                    + "NT: " + entry[0] + "\r\n"
                    + "NTS: " + nts + "\r\n"
                    + "SERVER: " + serverString() + "\r\n"
                    + "USN: " + entry[1] + "\r\n"
                    + "\r\n";
            sendMulticast(group, message);
        }
    }

    /** Sends a multicast datagram over every usable interface. */
    private void sendMulticast(InetAddress group, String message) {
        byte[] data = message.getBytes(StandardCharsets.UTF_8);
        Enumeration<NetworkInterface> nis;
        try {
            nis = NetworkInterface.getNetworkInterfaces();
        } catch (SocketException e) {
            return;
        }
        boolean sentAny = false;
        if (nis != null) {
            while (nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                try {
                    if (!ni.isUp() || ni.isLoopback() || !ni.supportsMulticast()
                            || ni.getInterfaceAddresses().isEmpty()) {
                        continue;
                    }
                    MulticastSocket ms = new MulticastSocket();
                    ms.setInterface(firstV4(ni));
                    ms.send(new DatagramPacket(data, data.length,
                            new InetSocketAddress(group, PORT)), (byte) 4);
                    ms.close();
                    sentAny = true;
                } catch (IOException e) {
                    // interface not usable, try the next one
                }
            }
        }
        if (!sentAny) {
            try {
                DatagramSocket s = new DatagramSocket();
                s.send(new DatagramPacket(data, data.length,
                        new InetSocketAddress(group, PORT)));
                s.close();
            } catch (IOException e) {
                Log.w(TAG, "mcast announce failed: " + e.getMessage());
            }
        }
    }

    private static InetAddress firstV4(NetworkInterface ni) {
        for (java.net.InterfaceAddress ia : ni.getInterfaceAddresses()) {
            InetAddress a = ia.getAddress();
            if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()) {
                return a;
            }
        }
        return null;
    }

    private static String serverString() {
        return "Android/1.0 UPnP/1.1 FdeGallery/1.0";
    }

    private static String httpDate() {
        return DATE_FORMAT.get().format(new Date());
    }

    private static final ThreadLocal<SimpleDateFormat> DATE_FORMAT =
            ThreadLocal.withInitial(() -> new SimpleDateFormat(
                    "EEE, dd MMM yyyy HH:mm:ss z", Locale.US));

    private static void closeQuietly(MulticastSocket s) {
        if (s != null) {
            try {
                s.close();
            } catch (Exception ignore) {
            }
        }
    }
}
