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
import java.util.HashMap;
import java.util.Map;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

/**
 * Minimal UPnP SOAP 1.1 control client.
 *
 * <p>Invokes an action on a service control URL (e.g. AVTransport
 * {@code SetAVTransportURI}, {@code Play}, {@code Pause}...) and returns the
 * response envelope fields keyed by their local tag name.</p>
 *
 * <p>Kept dependency-free so it works with both the Gradle and the AOSP Soong
 * builds without any third-party UPnP library.</p>
 */
final class UpnpSoapClient {

    private static final String TAG = "UpnpSoapClient";
    private static final String SOAP_NS = "http://schemas.xmlsoap.org/soap/envelope/";

    private UpnpSoapClient() {
    }

    /** Thrown when a device answers with a UPnP SOAP fault. */
    static final class SoapFaultException extends IOException {
        final String faultCode;
        final String faultString;

        SoapFaultException(String faultCode, String faultString) {
            super("UPnP fault " + faultCode + ": " + faultString);
            this.faultCode = faultCode;
            this.faultString = faultString;
        }
    }

    /**
     * Invokes a SOAP action.
     *
     * @param controlUrl  absolute service control URL
     * @param serviceType service type URN, e.g. {@code urn:schemas-upnp-org:service:AVTransport:1}
     * @param action      action name, e.g. {@code SetAVTransportURI}
     * @param argNames    parallel array of argument names (may be {@code null})
     * @param argValues   parallel array of argument values
     */
    static Map<String, String> invoke(String controlUrl, String serviceType, String action,
                                      String[] argNames, String[] argValues) throws IOException {
        String body = buildRequest(serviceType, action, argNames, argValues);
        HttpURLConnection conn = (HttpURLConnection) new URL(controlUrl).openConnection();
        try {
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(6000);
            conn.setDoInput(true);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
            conn.setRequestProperty("SOAPACTION", "\"" + serviceType + "#" + action + "\"");
            conn.setRequestProperty("User-Agent", "Android/1.0 UPnP/1.1 FdeGallery/1.0");
            byte[] payload = body.getBytes("UTF-8");
            conn.setFixedLengthStreamingMode(payload.length);
            conn.getOutputStream().write(payload);
            conn.getOutputStream().flush();

            int code = conn.getResponseCode();
            InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String responseXml = in != null ? readStream(in) : "";
            Map<String, String> result = parseResponse(responseXml);
            if (result == null && code >= 400) {
                throw new IOException("UPnP HTTP " + code + " from " + controlUrl);
            }
            return result == null ? new HashMap<String, String>() : result;
        } finally {
            // HttpURLConnection is closed by disconnect(); fall back on exceptions.
            try {
                conn.disconnect();
            } catch (Exception ignore) {
            }
        }
    }

    private static String buildRequest(String serviceType, String action,
                                       String[] argNames, String[] argValues) {
        StringBuilder args = new StringBuilder();
        if (argNames != null) {
            for (int i = 0; i < argNames.length; i++) {
                String v = argValues != null && i < argValues.length ? argValues[i] : "";
                args.append('<').append(argNames[i]).append('>')
                        .append(v)
                        .append("</").append(argNames[i]).append('>');
            }
        }
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<s:Envelope xmlns:s=\"" + SOAP_NS + "\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body>"
                + "<u:" + action + " xmlns:u=\"" + serviceType + "\">"
                + args
                + "</u:" + action + ">"
                + "</s:Body></s:Envelope>";
    }

    /**
     * Parses a SOAP response and returns the fields of the first
     * {@code <...:XxxResponse>} element keyed by local tag name, or {@code null}
     * if the envelope contains a SOAP fault.
     */
    private static Map<String, String> parseResponse(String xml) throws IOException {
        if (xml == null || xml.trim().isEmpty()) {
            return null;
        }
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            try {
                factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            } catch (Exception ignore) {
                // Some Android XML implementations do not support this Apache feature.
            }
            DocumentBuilder builder = factory.newDocumentBuilder();
            Document doc = builder.parse(new InputSource(new StringReader(xml)));
            Element body = findElement(doc.getDocumentElement(), "Body");
            if (body == null) {
                return null;
            }
            NodeList children = body.getChildNodes();
            for (int i = 0; i < children.getLength(); i++) {
                Node node = children.item(i);
                if (node.getNodeType() != Node.ELEMENT_NODE) {
                    continue;
                }
                Element e = (Element) node;
                String local = localName(e);
                if (local.endsWith("Response")) {
                    Map<String, String> result = new HashMap<>();
                    collect(e, result);
                    return result;
                } else if (local.endsWith("Fault")) {
                    String code = childText(e, "faultcode");
                    String str = childText(e, "faultstring");
                    throw new SoapFaultException(code == null ? "" : code,
                            str == null ? "unknown" : str);
                }
            }
        } catch (SoapFaultException e) {
            throw e;
        } catch (Exception e) {
            Log.w(TAG, "SOAP response parse failed: " + e.getMessage());
        }
        return null;
    }

    private static void collect(Element parent, Map<String, String> out) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() != Node.ELEMENT_NODE) {
                continue;
            }
            Element e = (Element) node;
            if (e.hasChildNodes() && firstElementChild(e) != null) {
                collect(e, out);
            } else {
                out.put(localName(e), e.getTextContent() == null ? "" : e.getTextContent().trim());
            }
        }
    }

    private static String childText(Element parent, String localTag) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() == Node.ELEMENT_NODE
                    && localTag.equals(localName((Element) node))) {
                return node.getTextContent() == null ? "" : node.getTextContent().trim();
            }
        }
        return null;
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

    private static Element firstElementChild(Element parent) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() == Node.ELEMENT_NODE) {
                return (Element) node;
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

    private static String readStream(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int n;
        while ((n = in.read(buffer)) != -1) {
            out.write(buffer, 0, n);
        }
        in.close();
        return out.toString("UTF-8");
    }
}
