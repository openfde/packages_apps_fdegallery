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
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * HTTP server of the DLNA renderer: serves the UPnP device description + SCPD
 * documents and dispatches SOAP control requests to
 * {@link DlnaRendererManager}. Every path is reachable under the URL advertised
 * through SSDP ({@code http://<ip>:<port>/...}).
 */
final class DlnaRendererHttpServer {

    private static final String TAG = "DlnaRendererHttpServer";
    private static final int MAX_HEADER_BYTES = 32 * 1024;
    private static final Pattern TAG_RE =
            Pattern.compile("<([A-Za-z_][\\w]*)[^>]*>(.*?)</\\1>", Pattern.DOTALL);
    private static final Pattern SELF_CLOSING_RE =
            Pattern.compile("<([A-Za-z_][\\w]*)[^>]*/>");

    private final DlnaRendererManager manager;
    private final ServerSocket serverSocket;
    private final ExecutorService pool = Executors.newFixedThreadPool(3);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread acceptThread;

    DlnaRendererHttpServer(DlnaRendererManager manager) throws IOException {
        this.manager = manager;
        this.serverSocket = new ServerSocket(0);
        this.serverSocket.setReuseAddress(true);
    }

    void start() {
        if (running.getAndSet(true)) {
            return;
        }
        acceptThread = new Thread(this::acceptLoop, "dlna-renderer-http");
        acceptThread.start();
    }

    void stop() {
        running.set(false);
        try {
            serverSocket.close();
        } catch (IOException ignore) {
        }
        pool.shutdownNow();
        Thread t = acceptThread;
        if (t != null) {
            t.interrupt();
        }
    }

    int getPort() {
        return serverSocket.getLocalPort();
    }

    private void acceptLoop() {
        while (running.get()) {
            try {
                final Socket socket = serverSocket.accept();
                pool.execute(() -> handle(socket));
            } catch (IOException e) {
                if (running.get()) {
                    Log.w(TAG, "accept failed", e);
                }
                break;
            }
        }
    }

    private void handle(Socket socket) {
        try {
            socket.setSoTimeout(30_000);
            InputStream in = socket.getInputStream();
            DlnaHttpServer.Request request = DlnaHttpServer.Request.read(in);
            if (request == null) {
                return;
            }
            byte[] body = readBody(in, request.headers.get("content-length"));
            String path = requestPath(request.path);
            String method = request.method;
            if ("POST".equals(method) && path.startsWith("/upnp/control/")) {
                handleControl(socket, path, request, body);
            } else if ("SUBSCRIBE".equals(method) || "UNSUBSCRIBE".equals(method)) {
                handleSubscribe(socket, method);
            } else if ("GET".equals(method) || "HEAD".equals(method)) {
                handleGet(socket, method, path);
            } else {
                send(socket, 405, "text/plain", "Method Not Allowed".getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            // Client dropped the connection — normal.
        } finally {
            try {
                socket.close();
            } catch (IOException ignore) {
            }
        }
    }

    private void handleGet(Socket socket, String method, String path) throws IOException {
        String xml;
        switch (path) {
            case "/DMR-Description.xml":
                xml = buildDescription();
                break;
            case "/DMR-AVTransport-scpd.xml":
                xml = AV_SCPD;
                break;
            case "/DMR-RenderingControl-scpd.xml":
                xml = RC_SCPD;
                break;
            case "/DMR-ConnectionManager-scpd.xml":
                xml = CM_SCPD;
                break;
            default:
                xml = null;
                break;
        }
        if (xml == null) {
            send(socket, 404, "text/plain", "Not Found".getBytes(StandardCharsets.UTF_8));
            return;
        }
        send(socket, 200, "text/xml; charset=\"utf-8\"", xml.getBytes(StandardCharsets.UTF_8));
    }

    /** Minimal GENA subscription support so controllers do not fail handshake. */
    private void handleSubscribe(Socket socket, String method) throws IOException {
        String sid = "uuid:" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 32);
        String resp = "HTTP/1.1 200 OK\r\n"
                + "SID: " + sid + "\r\n"
                + "TIMEOUT: Second-1800\r\n"
                + "Content-Length: 0\r\n"
                + "Connection: close\r\n\r\n";
        socket.getOutputStream().write(resp.getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().flush();
    }

    // ---------------------------------------------------------------------
    // SOAP control
    // ---------------------------------------------------------------------

    private void handleControl(Socket socket, String path, DlnaHttpServer.Request request,
                               byte[] body) throws IOException {
        String service = DlnaRendererManager.CM_SERVICE;
        if (path.contains("AVTransport")) {
            service = DlnaRendererManager.AV_SERVICE;
        } else if (path.contains("RenderingControl")) {
            service = DlnaRendererManager.RC_SERVICE;
        }
        String action = actionName(request.headers.get("soapaction"), body);
        if (action == null) {
            sendSoapFault(socket, service, 401, "Invalid Action");
            return;
        }
        Map<String, String> args = parseArgs(body);
        try {
            Map<String, String> out = manager.executeAction(service, action, args);
            byte[] resp = buildSoapResponse(service, action, out)
                    .getBytes(StandardCharsets.UTF_8);
            send(socket, 200, "text/xml; charset=\"utf-8\"", resp);
        } catch (DlnaRendererManager.SoapFault fault) {
            sendSoapFault(socket, service, fault.code, fault.getMessage());
        } catch (RuntimeException e) {
            Log.w(TAG, "SOAP " + action + " failed", e);
            sendSoapFault(socket, service, 501, "Action Failed");
        }
    }

    private static String actionName(String soapAction, byte[] body) {
        if (soapAction != null) {
            String s = soapAction.trim();
            int hash = s.lastIndexOf('#');
            if (hash >= 0 && hash < s.length() - 1) {
                String name = s.substring(hash + 1).trim();
                if (name.endsWith("\"")) {
                    name = name.substring(0, name.length() - 1).trim();
                }
                return name;
            }
        }
        // Fallback: peek at the action element in the body.
        String text = body == null ? "" : new String(body, StandardCharsets.UTF_8);
        Matcher m = TAG_RE.matcher(text);
        while (m.find()) {
            String tag = m.group(1);
            if (tag.indexOf(':') >= 0) {
                tag = tag.substring(tag.indexOf(':') + 1);
            }
            if (tag.endsWith("Response") || "Envelope".equals(tag)
                    || "Body".equals(tag) || "InstanceID".equals(tag)) {
                continue;
            }
            return tag;
        }
        return null;
    }

    private static Map<String, String> parseArgs(byte[] body) {
        Map<String, String> args = new HashMap<>();
        if (body == null || body.length == 0) {
            return args;
        }
        String text = new String(body, StandardCharsets.UTF_8);
        Matcher m = TAG_RE.matcher(text);
        while (m.find()) {
            String tag = m.group(1);
            if (tag.indexOf(':') >= 0) {
                tag = tag.substring(tag.indexOf(':') + 1);
            }
            if ("Envelope".equals(tag) || "Body".equals(tag)
                    || tag.endsWith("setAVTransportURI") || tag.endsWith("Response")) {
                continue;
            }
            String value = m.group(2);
            if (!args.containsKey(tag)) {
                args.put(tag, value == null ? "" : value);
            }
        }
        // Self-closing empty args, e.g. <CurrentURIMetaData/>
        Matcher sc = SELF_CLOSING_RE.matcher(text);
        while (sc.find()) {
            String tag = sc.group(1);
            if (tag.indexOf(':') >= 0) {
                tag = tag.substring(tag.indexOf(':') + 1);
            }
            if (!args.containsKey(tag)) {
                args.put(tag, "");
            }
        }
        return args;
    }

    private void sendSoapFault(Socket socket, String service, int code, String message)
            throws IOException {
        byte[] resp = buildSoapFault(service, code, message).getBytes(StandardCharsets.UTF_8);
        send(socket, 500, "text/xml; charset=\"utf-8\"", resp);
    }

    // ---------------------------------------------------------------------
    // Response builders
    // ---------------------------------------------------------------------

    private static String buildSoapResponse(String service, String action,
                                            Map<String, String> args) {
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
                .append("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"")
                .append(" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">")
                .append("<s:Body><u:").append(action).append("Response xmlns:u=\"")
                .append(service).append("\">");
        for (Map.Entry<String, String> e : args.entrySet()) {
            sb.append('<').append(e.getKey()).append('>')
                    .append(esc(e.getValue()))
                    .append("</").append(e.getKey()).append('>');
        }
        sb.append("</u:").append(action).append("Response></s:Body></s:Envelope>");
        return sb.toString();
    }

    private static String buildSoapFault(String service, int code, String message) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\""
                + " s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body><s:Fault>"
                + "<faultcode>s:Client</faultcode>"
                + "<faultstring>UPnPError</faultstring>"
                + "<detail><UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\">"
                + "<errorCode>" + code + "</errorCode>"
                + "<errorDescription>" + esc(message == null ? "Action Failed" : message)
                + "</errorDescription>"
                + "</UPnPError></detail></s:Fault></s:Body></s:Envelope>";
    }

    private String buildDescription() {
        String ip = manager.getLanIp();
        if (ip == null) {
            ip = "127.0.0.1";
        }
        String uuid = manager.getUuid();
        String base = "http://" + ip + ":" + manager.getHttpPort();
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<root xmlns=\"urn:schemas-upnp-org:device-1-0\">"
                + "<specVersion><major>1</major><minor>0</minor></specVersion>"
                + "<device>"
                + "<deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>"
                + "<friendlyName>FdeGallery (" + esc(ip) + ")</friendlyName>"
                + "<manufacturer>OpenFDE</manufacturer>"
                + "<manufacturerURL>http://www.openfde.com/</manufacturerURL>"
                + "<modelDescription>FdeGallery DLNA Media Renderer</modelDescription>"
                + "<modelName>FdeGallery</modelName>"
                + "<modelNumber>1.0</modelNumber>"
                + "<serialNumber>00000001</serialNumber>"
                + "<UDN>" + uuid + "</UDN>"
                + "<serviceList>"
                + service("urn:schemas-upnp-org:service:AVTransport:1",
                        "urn:upnp-org:serviceId:AVTransport",
                        "/DMR-AVTransport-scpd.xml",
                        "/upnp/control/DMR-AVTransport",
                        "/upnp/event/DMR-AVTransport", base)
                + service("urn:schemas-upnp-org:service:RenderingControl:1",
                        "urn:upnp-org:serviceId:RenderingControl",
                        "/DMR-RenderingControl-scpd.xml",
                        "/upnp/control/DMR-RenderingControl",
                        "/upnp/event/DMR-RenderingControl", base)
                + service("urn:schemas-upnp-org:service:ConnectionManager:1",
                        "urn:upnp-org:serviceId:ConnectionManager",
                        "/DMR-ConnectionManager-scpd.xml",
                        "/upnp/control/DMR-ConnectionManager",
                        "/upnp/event/DMR-ConnectionManager", base)
                + "</serviceList>"
                + "</device></root>";
    }

    private static String service(String type, String id, String scpd,
                                  String control, String event, String base) {
        return "<service>"
                + "<serviceType>" + type + "</serviceType>"
                + "<serviceId>" + id + "</serviceId>"
                + "<SCPDURL>" + base + scpd + "</SCPDURL>"
                + "<controlURL>" + base + control + "</controlURL>"
                + "<eventSubURL>" + base + event + "</eventSubURL>"
                + "</service>";
    }

    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    // ---------------------------------------------------------------------
    // I/O helpers
    // ---------------------------------------------------------------------

    private static String requestPath(String raw) {
        int q = raw.indexOf('?');
        return q >= 0 ? raw.substring(0, q) : raw;
    }

    private static byte[] readBody(InputStream in, String contentLength) throws IOException {
        int len;
        try {
            len = contentLength == null ? 0 : Integer.parseInt(contentLength.trim());
        } catch (NumberFormatException e) {
            len = 0;
        }
        if (len <= 0 || len > 1024 * 1024) {
            return new byte[0];
        }
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) {
                break;
            }
            off += n;
        }
        return off == len ? buf : java.util.Arrays.copyOf(buf, off);
    }

    private static void send(Socket socket, int code, String contentType, byte[] body)
            throws IOException {
        OutputStream out = socket.getOutputStream();
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code);
        if (code == 200) {
            sb.append(" OK");
        } else if (code == 404) {
            sb.append(" Not Found");
        } else if (code == 405) {
            sb.append(" Method Not Allowed");
        } else if (code == 500) {
            sb.append(" Internal Server Error");
        }
        sb.append("\r\n")
                .append("Content-Type: ").append(contentType).append("\r\n")
                .append("Content-Length: ").append(body == null ? 0 : body.length).append("\r\n")
                .append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        if (body != null && body.length > 0) {
            out.write(body);
        }
        out.flush();
    }

    // ---------------------------------------------------------------------
    // SCPD documents (minimal but complete for the supported actions)
    // ---------------------------------------------------------------------

    private static final String AV_SCPD =
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
            + "<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\">"
            + "<specVersion><major>1</major><minor>0</minor></specVersion>"
            + "<actionList>"
            + action("SetAVTransportURI",
                    arg("InstanceID", "A_ARG_TYPE_InstanceID"),
                    arg("CurrentURI", "A_ARG_TYPE_URI"),
                    arg("CurrentURIMetaData", "A_ARG_TYPE_URIMetaData"))
            + action("Play", arg("InstanceID", "A_ARG_TYPE_InstanceID"),
                    arg("Speed", "PlaybackStorageMedium"))
            + action("Pause", arg("InstanceID", "A_ARG_TYPE_InstanceID"))
            + action("Stop", arg("InstanceID", "A_ARG_TYPE_InstanceID"))
            + action("Seek", arg("InstanceID", "A_ARG_TYPE_InstanceID"),
                    arg("Unit", "A_ARG_TYPE_SeekMode"),
                    arg("Target", "A_ARG_TYPE_SeekTarget"))
            + action("SetPlayMode", arg("InstanceID", "A_ARG_TYPE_InstanceID"),
                    arg("NewPlayMode", "CurrentPlayMode"))
            + action("GetTransportInfo",
                    inArg("InstanceID", "A_ARG_TYPE_InstanceID"),
                    outArg("CurrentTransportState", "TransportState"),
                    outArg("CurrentTransportStatus", "TransportStatus"),
                    outArg("CurrentSpeed", "PlaybackStorageMedium"))
            + action("GetPositionInfo",
                    inArg("InstanceID", "A_ARG_TYPE_InstanceID"),
                    outArg("Track", "A_ARG_TYPE_Track"),
                    outArg("TrackDuration", "A_ARG_TYPE_TrackDuration"),
                    outArg("TrackMetaData", "A_ARG_TYPE_URIMetaData"),
                    outArg("TrackURI", "A_ARG_TYPE_URI"),
                    outArg("RelTime", "A_ARG_TYPE_SeekTarget"),
                    outArg("AbsTime", "A_ARG_TYPE_SeekTarget"),
                    outArg("RelCount", "A_ARG_TYPE_Count"),
                    outArg("AbsCount", "A_ARG_TYPE_Count"))
            + action("GetTransportSettings",
                    inArg("InstanceID", "A_ARG_TYPE_InstanceID"),
                    outArg("PlayMode", "CurrentPlayMode"),
                    outArg("RecQualityMode", "A_ARG_TYPE_RecQualityMode"))
            + action("GetMediaInfo",
                    inArg("InstanceID", "A_ARG_TYPE_InstanceID"),
                    outArg("NumberOfTracks", "A_ARG_TYPE_Track"),
                    outArg("CurrentTrack", "A_ARG_TYPE_Track"),
                    outArg("MediaDuration", "A_ARG_TYPE_TrackDuration"),
                    outArg("CurrentURIMetaData", "A_ARG_TYPE_URIMetaData"),
                    outArg("CurrentURI", "A_ARG_TYPE_URI"),
                    outArg("NextURI", "A_ARG_TYPE_URI"),
                    outArg("NextURIMetaData", "A_ARG_TYPE_URIMetaData"),
                    outArg("PlayMedium", "PlaybackStorageMedium"),
                    outArg("RecordMedium", "RecordStorageMedium"),
                    outArg("WriteStatus", "RecordMediumWriteStatus"))
            + action("GetDeviceCapabilities",
                    inArg("InstanceID", "A_ARG_TYPE_InstanceID"),
                    outArg("PlayMedia", "PossiblePlaybackStorageMedia"),
                    outArg("RecMedia", "PossibleRecordStorageMedia"),
                    outArg("RecQualityModes", "PossibleRecordQualityModes"))
            + action("SetNextAVTransportURI",
                    arg("InstanceID", "A_ARG_TYPE_InstanceID"),
                    arg("NextURI", "A_ARG_TYPE_URI"),
                    arg("NextURIMetaData", "A_ARG_TYPE_URIMetaData"))
            + "</actionList>"
            + "<serviceStateTable>"
            + stateVar("TransportState", "string", "STOPPED",
                    "STOPPED,PLAYING,TRANSITIONING,PAUSED_PLAYBACK,NO_MEDIA_PRESENT")
            + stateVar("TransportStatus", "string", "OK", "OK,ERROR_OCCURRED")
            + stateVar("PlaybackStorageMedium", "string", "NETWORK",
                    "NETWORK")
            + stateVar("RecordStorageMedium", "string", "NOT_IMPLEMENTED",
                    "NOT_IMPLEMENTED")
            + stateVar("CurrentPlayMode", "string", "NORMAL", "NORMAL")
            + stateVar("RecordMediumWriteStatus", "string", "NOT_IMPLEMENTED",
                    "NOT_IMPLEMENTED")
            + stateVar("PossiblePlaybackStorageMedia", "string", "NETWORK",
                    "NETWORK")
            + stateVar("PossibleRecordStorageMedia", "string", "NOT_IMPLEMENTED",
                    "NOT_IMPLEMENTED")
            + stateVar("PossibleRecordQualityModes", "string", "EP", "EP")
            + simpleState("A_ARG_TYPE_InstanceID", "ui4")
            + simpleState("A_ARG_TYPE_URI", "uri")
            + simpleState("A_ARG_TYPE_URIMetaData", "string")
            + simpleState("A_ARG_TYPE_Track", "ui4")
            + simpleState("A_ARG_TYPE_TrackDuration", "string")
            + simpleState("A_ARG_TYPE_SeekMode", "string")
            + simpleState("A_ARG_TYPE_SeekTarget", "string")
            + simpleState("A_ARG_TYPE_Count", "ui4")
            + simpleState("A_ARG_TYPE_RecQualityMode", "string")
            + "</serviceStateTable></scpd>";

    private static final String RC_SCPD =
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
            + "<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\">"
            + "<specVersion><major>1</major><minor>0</minor></specVersion>"
            + "<actionList>"
            + action("GetVolume", inArg("InstanceID", "A_ARG_TYPE_InstanceID"),
                    arg("Channel", "A_ARG_TYPE_Channel"),
                    outArg("CurrentVolume", "Volume"))
            + action("SetVolume", arg("InstanceID", "A_ARG_TYPE_InstanceID"),
                    arg("Channel", "A_ARG_TYPE_Channel"),
                    arg("DesiredVolume", "Volume"))
            + action("GetMute", inArg("InstanceID", "A_ARG_TYPE_InstanceID"),
                    arg("Channel", "A_ARG_TYPE_Channel"),
                    outArg("CurrentMute", "Mute"))
            + action("SetMute", arg("InstanceID", "A_ARG_TYPE_InstanceID"),
                    arg("Channel", "A_ARG_TYPE_Channel"),
                    arg("DesiredMute", "Mute"))
            + action("GetPresets", inArg("InstanceID", "A_ARG_TYPE_InstanceID"),
                    arg("Channel", "A_ARG_TYPE_Channel"),
                    outArg("CurrentPresetNameList", "PresetNameList"))
            + "</actionList>"
            + "<serviceStateTable>"
            + stateVar("Volume", "ui2", "70", "0,100")
            + stateVar("Mute", "boolean", "0", "0,1")
            + stateVar("PresetNameList", "string", "", "")
            + simpleState("A_ARG_TYPE_InstanceID", "ui4")
            + simpleState("A_ARG_TYPE_Channel", "string")
            + "</serviceStateTable></scpd>";

    private static final String CM_SCPD =
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
            + "<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\">"
            + "<specVersion><major>1</major><minor>0</minor></specVersion>"
            + "<actionList>"
            + action("GetProtocolInfo",
                    outArg("Source", "SourceProtocolInfo"),
                    outArg("Sink", "SinkProtocolInfo"))
            + action("GetCurrentConnectionIDs",
                    outArg("ConnectionIDs", "CurrentConnectionIDs"))
            + action("GetCurrentConnectionInfo",
                    arg("ConnectionID", "A_ARG_TYPE_ConnectionID"),
                    outArg("RcsID", "A_ARG_TYPE_RcsID"),
                    outArg("AVTransportID", "A_ARG_TYPE_AVTransportID"),
                    outArg("ProtocolInfo", "A_ARG_TYPE_ProtocolInfo"),
                    outArg("PeerConnectionManager", "A_ARG_TYPE_ConnectionManager"),
                    outArg("PeerConnectionID", "A_ARG_TYPE_ConnectionID"),
                    outArg("Direction", "A_ARG_TYPE_Direction"),
                    outArg("Status", "A_ARG_TYPE_ConnectionStatus"))
            + "</actionList>"
            + "<serviceStateTable>"
            + simpleState("SourceProtocolInfo", "string")
            + simpleState("SinkProtocolInfo", "string")
            + simpleState("CurrentConnectionIDs", "string")
            + simpleState("A_ARG_TYPE_ConnectionID", "i4")
            + simpleState("A_ARG_TYPE_RcsID", "i4")
            + simpleState("A_ARG_TYPE_AVTransportID", "i4")
            + simpleState("A_ARG_TYPE_ProtocolInfo", "string")
            + simpleState("A_ARG_TYPE_ConnectionManager", "string")
            + simpleState("A_ARG_TYPE_Direction", "string")
            + simpleState("A_ARG_TYPE_ConnectionStatus", "string")
            + "</serviceStateTable></scpd>";

    private static String action(String name, String... args) {
        StringBuilder sb = new StringBuilder("<action><name>").append(name)
                .append("</name><argumentList>");
        for (String a : args) {
            sb.append(a);
        }
        return sb.append("</argumentList></action>").toString();
    }

    private static String arg(String name, String related) {
        return "<argument><name>" + name + "</name><direction>in</direction>"
                + "<relatedStateVariable>" + related + "</relatedStateVariable></argument>";
    }

    private static String inArg(String name, String related) {
        return arg(name, related);
    }

    private static String outArg(String name, String related) {
        return "<argument><name>" + name + "</name><direction>out</direction>"
                + "<relatedStateVariable>" + related + "</relatedStateVariable></argument>";
    }

    private static String stateVar(String name, String dataType, String defaultValue,
                                   String allowed) {
        return "<stateVariable sendEvents=\"yes\"><name>" + name + "</name>"
                + "<dataType>" + dataType + "</dataType>"
                + "<defaultValue>" + defaultValue + "</defaultValue>"
                + "<allowedValueList>" + allowedList(allowed)
                + "</allowedValueList></stateVariable>";
    }

    private static String allowedList(String commaList) {
        if (commaList == null || commaList.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String v : commaList.split(",")) {
            sb.append("<allowedValue>").append(v.trim()).append("</allowedValue>");
        }
        return sb.toString();
    }

    private static String simpleState(String name, String dataType) {
        return "<stateVariable sendEvents=\"no\"><name>" + name + "</name>"
                + "<dataType>" + dataType + "</dataType></stateVariable>";
    }
}
