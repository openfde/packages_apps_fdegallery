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

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.net.HttpURLConnection;
import java.net.URL;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

/**
 * Fetches and parses an UPnP device description document into a {@link DlnaDevice}.
 *
 * <p>Resolves relative service control URLs against the description location and
 * only keeps renderers that expose an AVTransport service (the ones we can push
 * playback to).</p>
 */
final class DeviceDescriptionParser {

    private static final String TAG = "DeviceDescriptionParser";
    private static final String AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport";
    private static final String RENDERING_CONTROL = "urn:schemas-upnp-org:service:RenderingControl";

    private DeviceDescriptionParser() {
    }

    /**
     * @return a playable {@link DlnaDevice}, or {@code null} if the description
     * could not be fetched, parsed, or the device exposes no AVTransport service.
     */
    static DlnaDevice parse(String location, String usn, String st) {
        if (location == null) {
            return null;
        }
        Document doc;
        try {
            doc = fetch(location);
        } catch (Exception e) {
            Log.w(TAG, "fetch description failed: " + location + " -> " + e.getMessage());
            return null;
        }
        if (doc == null) {
            return null;
        }

        Element device = findElement(doc.getDocumentElement(), "device");
        if (device == null) {
            return null;
        }

        String deviceType = text(device, "deviceType");
        String friendlyName = text(device, "friendlyName");
        String modelName = text(device, "modelName");
        String udn = text(device, "UDN");
        if (udn == null) {
            udn = usn;
        }

        // Locate AVTransport + RenderingControl services.
        Element avService = null;
        Element rcService = null;
        Element serviceList = findElement(device, "serviceList");
        if (serviceList != null) {
            NodeList services = serviceList.getChildNodes();
            for (int i = 0; i < services.getLength(); i++) {
                Node node = services.item(i);
                if (node.getNodeType() != Node.ELEMENT_NODE) {
                    continue;
                }
                Element service = (Element) node;
                String serviceType = text(service, "serviceType");
                if (serviceType != null && serviceType.startsWith(AV_TRANSPORT) && avService == null) {
                    avService = service;
                } else if (serviceType != null && serviceType.startsWith(RENDERING_CONTROL)
                        && rcService == null) {
                    rcService = service;
                }
            }
        }

        if (avService == null) {
            // A renderer we cannot control — ignore (e.g. pure media servers).
            return null;
        }

        String avControl = resolve(location, text(avService, "controlURL"));
        String rcControl = rcService != null ? resolve(location, text(rcService, "controlURL")) : "";
        if (avControl == null) {
            return null;
        }

        String iconUrl = "";
        Element iconList = findElement(device, "iconList");
        if (iconList != null) {
            NodeList icons = iconList.getChildNodes();
            for (int i = 0; i < icons.getLength(); i++) {
                Node node = icons.item(i);
                if (node.getNodeType() == Node.ELEMENT_NODE) {
                    String url = text((Element) node, "url");
                    String resolved = resolve(location, url);
                    if (resolved != null) {
                        iconUrl = resolved;
                        break;
                    }
                }
            }
        }

        return new DlnaDevice(udn, friendlyName, modelName, deviceType, location, iconUrl,
                avControl, rcControl,
                text(avService, "serviceType"),
                rcService != null ? text(rcService, "serviceType") : "",
                st == null ? "" : st);
    }

    private static Document fetch(String location) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(location).openConnection();
        try {
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            conn.setRequestProperty("Accept", "text/xml, application/xml, */*");
            conn.setRequestProperty("User-Agent", "Android/1.0 UPnP/1.1 FdeGallery/1.0");
            int code = conn.getResponseCode();
            if (code >= 300 || code < 200) {
                return null;
            }
            InputStream in = conn.getInputStream();
            String xml = readStream(in);
            return parseXml(xml);
        } catch (Exception e) {
            Log.w(TAG, "parse description xml failed: " + e.getMessage());
            return null;
        } finally {
            try {
                conn.disconnect();
            } catch (Exception ignore) {
            }
        }
    }

    private static Document parseXml(String xml) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            try {
                factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            } catch (Exception ignore) {
            }
            DocumentBuilder builder = factory.newDocumentBuilder();
            return builder.parse(new InputSource(new StringReader(xml)));
        } catch (Exception e) {
            Log.w(TAG, "parse xml failed: " + e.getMessage());
            return null;
        }
    }

    private static String resolve(String base, String url) {
        if (url == null || url.trim().isEmpty()) {
            return null;
        }
        try {
            return new URL(new URL(base), url.trim()).toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static String text(Element parent, String localTag) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() == Node.ELEMENT_NODE &&
                    localTag.equals(localName((Element) node))) {
                if (node.hasChildNodes()) {
                    return node.getTextContent() == null ? null : node.getTextContent().trim();
                }
                return "";
            }
        }
        return null;
    }

    private static String localName(Element e) {
        String local = e.getLocalName();
        if (local != null) {
            return local;
        }
        String name = e.getNodeName();
        int idx = name.indexOf(':');
        return idx >= 0 ? name.substring(idx + 1) : name;
    }

    private static Element findElement(Element parent, String localTag) {
        if (localTag.equals(localName(parent))) {
            return parent;
        }
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() == Node.ELEMENT_NODE) {
                Element found = findElement((Element) node, localTag);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static String readStream(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int n;
        while ((n = in.read(buffer)) != -1) {
            out.write(buffer, 0, n);
        }
        in.close();
        return out.toString("UTF-8");
    }
}
