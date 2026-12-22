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

import android.annotation.SuppressLint;
import android.util.Log;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Minimal SSDP discovery client (UPnP / DLNA).
 *
 * <p>Periodically multicasts {@code M-SEARCH} packets to 239.255.255.250:1900 and
 * collects the unicast responses. Responses are filtered to UPnP devices and
 * reported through {@link Listener#onDeviceFound(String, String, String)} with the
 * absolute description {@code LOCATION} URL, {@code USN} and {@code ST}.</p>
 *
 * <p>Device description fetching/parsing is intentionally kept outside this class
 * (see {@link DeviceDescriptionParser}); only raw SSDP entries are surfaced here.</p>
 */
final class SsdpDiscovery {

    private static final String TAG = "SsdpDiscovery";
    private static final String SSDP_HOST = "239.255.255.250";
    private static final int SSDP_PORT = 1900;
    private static final int RECEIVE_TIMEOUT_MS = 4200;
    private static final int SCAN_BETWEEN_DELAY_MS = 150;

    /** Search targets (ST) covering TVs / renderers and, as a fallback, all devices. */
    private static final String[] SEARCH_TARGETS = {
            "urn:schemas-upnp-org:device:MediaRenderer:1",
            "urn:schemas-upnp-org:service:AVTransport:1",
            "ssdp:all",
    };

    interface Listener {
        /** Called (worker thread) when an SSDP response for a device is received. */
        void onDeviceFound(String location, String usn, String st);

        /** Called (worker thread) when discovery has been stopped. */
        void onScanStopped();
    }

    private final Listener listener;
    private final long rescanDelayMs;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Set<String> seen = new HashSet<>();
    private Thread thread;
    private volatile DatagramSocket socket;

    SsdpDiscovery(Listener listener, long rescanDelayMs) {
        this.listener = listener;
        this.rescanDelayMs = rescanDelayMs;
    }

    synchronized void start() {
        if (running.get()) {
            return;
        }
        running.set(true);
        seen.clear();
        thread = new Thread(this::scanLoop, "ssdp-discovery");
        thread.start();
    }

    synchronized void stop() {
        running.set(false);
        DatagramSocket s = socket;
        if (s != null) {
            try {
                s.close();
            } catch (Exception ignore) {
            }
        }
        Thread t = thread;
        if (t != null) {
            t.interrupt();
            thread = null;
        }
    }

    boolean isRunning() {
        return running.get();
    }

    private void scanLoop() {
        int consecutiveFailures = 0;
        while (running.get()) {
            try {
                oneScan();
                consecutiveFailures = 0;
            } catch (Exception e) {
                Log.w(TAG, "SSDP scan failed", e);
                if (++consecutiveFailures > 4) {
                    break;
                }
            }
            if (!running.get()) {
                break;
            }
            try {
                Thread.sleep(rescanDelayMs);
            } catch (InterruptedException e) {
                break;
            }
        }
        closeSocket();
        if (listener != null) {
            listener.onScanStopped();
        }
    }

    @SuppressLint("DefaultLocale")
    private void oneScan() throws IOException {
        DatagramSocket s = new DatagramSocket(0);
        s.setBroadcast(true);
        s.setSoTimeout(RECEIVE_TIMEOUT_MS);
        socket = s;

        InetAddress group = InetAddress.getByName(SSDP_HOST);
        for (String st : SEARCH_TARGETS) {
            String request = "M-SEARCH * HTTP/1.1\r\n"
                    + "HOST: " + SSDP_HOST + ":" + SSDP_PORT + "\r\n"
                    + "MAN: \"ssdp:discover\"\r\n"
                    + "MX: 2\r\n"
                    + "ST: " + st + "\r\n"
                    + "USER-AGENT: Android/1.0 UPnP/1.1 FdeGallery/1.0\r\n"
                    + "\r\n";
            byte[] data = request.getBytes();
            DatagramPacket packet = new DatagramPacket(
                    data, data.length, new InetSocketAddress(group, SSDP_PORT));
            try {
                s.send(packet);
            } catch (IOException e) {
                Log.w(TAG, "SSDP send failed", e);
            }
            try {
                Thread.sleep(SCAN_BETWEEN_DELAY_MS);
            } catch (InterruptedException e) {
                return;
            }
        }

        long endTime = System.currentTimeMillis() + RECEIVE_TIMEOUT_MS;
        byte[] buffer = new byte[8192];
        while (System.currentTimeMillis() < endTime) {
            DatagramPacket p = new DatagramPacket(buffer, buffer.length);
            try {
                s.receive(p);
            } catch (SocketTimeoutException e) {
                break;
            } catch (IOException e) {
                continue;
            }
            String payload = new String(p.getData(), 0, p.getLength());
            parseResponse(payload);
        }
        closeSocket();
    }

    private void closeSocket() {
        DatagramSocket s = socket;
        if (s != null) {
            try {
                s.close();
            } catch (Exception ignore) {
            }
            socket = null;
        }
    }

    private void parseResponse(String response) {
        String location = null;
        String usn = null;
        String st = null;
        String[] lines = response.split("\r?\n");
        for (String line : lines) {
            int idx = line.indexOf(':');
            if (idx <= 0) {
                continue;
            }
            String key = line.substring(0, idx).trim().toLowerCase();
            String value = line.substring(idx + 1).trim();
            if ("location".equals(key)) {
                location = value;
            } else if ("usn".equals(key)) {
                usn = value;
            } else if ("st".equals(key)) {
                st = value;
            }
        }
        if (location == null
                || !location.toLowerCase().startsWith("http")) {
            return;
        }
        final String dedupeKey = (usn != null && !usn.isEmpty()) ? usn : location;
        synchronized (seen) {
            if (seen.contains(dedupeKey)) {
                return;
            }
            seen.add(dedupeKey);
        }
        if (listener != null) {
            listener.onDeviceFound(location, usn == null ? "" : usn, st == null ? "" : st);
        }
    }
}
