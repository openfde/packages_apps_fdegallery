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

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Tiny embedded HTTP server that streams a single local media item to a DLNA
 * renderer. Supports HTTP Range requests so the TV can seek, and emits DLNA
 * friendly response headers.
 *
 * <p>Serves either a plain file path or a {@code content://} URI through the
 * {@link ContentResolver}.</p>
 */
final class DlnaHttpServer {

    private static final String TAG = "DlnaHttpServer";
    private static final String DLNA_FLAGS =
            "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000";
    private static final int CHUNK_SIZE = 64 * 1024;
    private static final int MAX_HEADER_BYTES = 32 * 1024;

    private final Context appContext;
    private final boolean fileMode;
    private final File file;
    private final String contentUri;
    private final String mime;

    private ServerSocket serverSocket;
    private ExecutorService pool;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile int port;
    private Thread acceptThread;

    DlnaHttpServer(Context context, String filePath, Uri contentUri, String mime)
            throws IOException {
        this.appContext = context.getApplicationContext();
        boolean isContent = contentUri != null;
        this.fileMode = !isContent;
        if (isContent) {
            this.contentUri = contentUri.toString();
            this.file = null;
        } else {
            if (filePath == null) {
                throw new IOException("null file path");
            }
            this.file = new File(filePath);
            if (!this.file.isFile()) {
                throw new FileNotFoundException("media file not found: " + filePath);
            }
            this.contentUri = null;
        }
        this.mime = (mime == null || mime.isEmpty()) ? "video/mp4" : mime;

        this.serverSocket = new ServerSocket(0);
        this.serverSocket.setReuseAddress(true);
        this.port = serverSocket.getLocalPort();
    }

    void start() {
        if (running.getAndSet(true)) {
            return;
        }
        pool = Executors.newFixedThreadPool(2);
        acceptThread = new Thread(this::acceptLoop, "dlna-http-accept");
        acceptThread.start();
    }

    void stop() {
        running.set(false);
        try {
            if (serverSocket != null) {
                serverSocket.close();
            }
        } catch (IOException ignore) {
        }
        if (pool != null) {
            pool.shutdownNow();
        }
        Thread t = acceptThread;
        if (t != null) {
            t.interrupt();
        }
    }

    int getPort() {
        return port;
    }

    String getUrl(String hostIp) {
        return "http://" + hostIp + ":" + port + "/media";
    }

    String getMime() {
        return mime;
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
            socket.setSoTimeout(120_000);
            InputStream in = socket.getInputStream();
            Request request = Request.read(in);
            if (request == null) {
                return;
            }
            String path = request.path.toLowerCase();
            if (!path.startsWith("/media")) {
                writeResponse(socket, 404, "text/plain", null, null,
                        "Not Found".getBytes("UTF-8"));
                return;
            }
            if ("GET".equals(request.method) || "HEAD".equals(request.method)) {
                serveMedia(socket, request);
            } else {
                writeResponse(socket, 405, "text/plain", null, null,
                        "Method Not Allowed".getBytes("UTF-8"));
            }
        } catch (IOException e) {
            // Client dropped the connection (e.g. user seeks, switches track) — normal.
        } finally {
            try {
                socket.close();
            } catch (IOException ignore) {
            }
        }
    }

    private void serveMedia(Socket socket, Request request) throws IOException {
        OutputStream out = socket.getOutputStream();
        long length;
        if (fileMode) {
            length = file.length();
        } else {
            try {
                length = queryContentLength();
            } catch (Exception e) {
                length = -1;
            }
        }

        String rangeHeader = request.headers.get("range");
        Range range = Range.parse(rangeHeader, length);
        if (range == null && rangeHeader != null && length >= 0) {
            // Malformed range -> 416.
            String contentRange = "bytes */" + length;
            out.write(("HTTP/1.1 416 Requested Range Not Satisfiable\r\n"
                    + "Content-Range: " + contentRange + "\r\n"
                    + "Content-Length: 0\r\n\r\n").getBytes("UTF-8"));
            out.flush();
            return;
        }

        long start = range != null ? range.start : 0;
        long end = range != null ? (range.end >= 0 ? range.end : length - 1) : length - 1;
        long count = -1;
        boolean partial = false;
        if (length >= 0) {
            if (end >= length) {
                end = length - 1;
            }
            if (range == null) {
                count = length;
            } else {
                count = end - start + 1;
                partial = true;
            }
        } else {
            count = -1; // unknown length: stream whole body until EOF
        }

        StringBuilder head = new StringBuilder();
        if (partial) {
            head.append("HTTP/1.1 206 Partial Content\r\n");
        } else {
            head.append("HTTP/1.1 200 OK\r\n");
        }
        head.append("Content-Type: ").append(mime).append("\r\n")
                .append("Accept-Ranges: bytes\r\n")
                .append("ContentFeatures.DLNA.ORG: ").append(DLNA_FLAGS).append("\r\n")
                .append("TransferMode.DLNA.ORG: Streaming\r\n")
                .append("Cache-Control: no-cache\r\n");
        if (length >= 0) {
            head.append("Content-Length: ").append(count >= 0 ? count : 0).append("\r\n");
        }
        if (partial && length >= 0) {
            head.append("Content-Range: bytes ").append(start).append('-')
                    .append(end).append('/').append(length).append("\r\n");
        }
        head.append("Connection: close\r\n\r\n");
        out.write(head.toString().getBytes("UTF-8"));
        out.flush();

        if ("HEAD".equals(request.method)) {
            return;
        }
        if (count == 0) {
            return;
        }
        try (InputStream src = openSource(start, length >= 0 ? count : -1)) {
            byte[] buffer = new byte[CHUNK_SIZE];
            long remaining = count > 0 ? count : Long.MAX_VALUE;
            int n;
            while (remaining > 0 && (n = src.read(buffer, 0,
                    (int) Math.min(buffer.length, remaining))) != -1) {
                out.write(buffer, 0, n);
                out.flush();
                remaining -= n;
            }
        }
    }

    private long queryContentLength() throws IOException {
        ContentResolver resolver = appContext.getContentResolver();
        ParcelFileDescriptor pfd = resolver.openFileDescriptor(Uri.parse(contentUri), "r");
        if (pfd != null) {
            try {
                long len = pfd.getStatSize();
                if (len >= 0) {
                    return len;
                }
            } finally {
                try {
                    pfd.close();
                } catch (IOException ignore) {
                }
            }
        }
        return -1;
    }

    private InputStream openSource(long position, long count) throws IOException {
        if (fileMode) {
            RandomAccessFile raf = new RandomAccessFile(file, "r");
            if (position > 0) {
                raf.seek(position);
            }
            return new RandomAccessSource(raf, count);
        }
        ContentResolver resolver = appContext.getContentResolver();
        ParcelFileDescriptor pfd = resolver.openFileDescriptor(Uri.parse(contentUri), "r");
        if (pfd != null) {
            ParcelFileDescriptor.AutoCloseInputStream fis =
                    new ParcelFileDescriptor.AutoCloseInputStream(pfd);
            try {
                if (position > 0) {
                    try {
                        fis.getChannel().position(position);
                    } catch (IOException e) {
                        skipExactly(fis, position);
                    }
                }
            } catch (RuntimeException e) {
                fis.close();
                throw e;
            }
            return fis;
        }
        InputStream in = resolver.openInputStream(Uri.parse(contentUri));
        if (in == null) {
            throw new IOException("cannot open content stream");
        }
        if (position > 0) {
            skipExactly(in, position);
        }
        return in;
    }

    /** RandomAccessFile backed stream that stops at {@code count} bytes when known. */
    private static final class RandomAccessSource extends InputStream {
        private final RandomAccessFile raf;
        private long remaining;

        RandomAccessSource(RandomAccessFile raf, long remaining) {
            this.raf = raf;
            this.remaining = remaining;
        }

        @Override
        public int read() throws IOException {
            if (remaining == 0) {
                return -1;
            }
            int b = raf.read();
            if (b >= 0 && remaining > 0 && remaining != Long.MAX_VALUE) {
                remaining--;
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining == 0) {
                return -1;
            }
            if (remaining != Long.MAX_VALUE) {
                len = (int) Math.min(len, remaining);
            }
            int n = raf.read(b, off, len);
            if (n > 0 && remaining != Long.MAX_VALUE) {
                remaining -= n;
            }
            return n;
        }

        @Override
        public void close() throws IOException {
            raf.close();
        }
    }

    private static void skipExactly(InputStream in, long count) throws IOException {
        long skipped = 0;
        while (skipped < count) {
            long s = in.skip(count - skipped);
            if (s <= 0) {
                if (in.read() < 0) {
                    break;
                }
                skipped++;
            } else {
                skipped += s;
            }
        }
    }

    private static void writeResponse(Socket socket, int code, String contentType,
                                      String contentRange, String contentLength, byte[] body)
            throws IOException {
        OutputStream out = socket.getOutputStream();
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(" Status\r\n");
        if (contentType != null) {
            sb.append("Content-Type: ").append(contentType).append("\r\n");
        }
        if (contentRange != null) {
            sb.append("Content-Range: ").append(contentRange).append("\r\n");
        }
        sb.append("Content-Length: ").append(contentLength != null ? contentLength
                : (body != null ? body.length : 0)).append("\r\n");
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes("UTF-8"));
        if (body != null) {
            out.write(body);
        }
        out.flush();
    }

    /** Parsed HTTP request line + headers. */
    private static final class Request {
        final String method;
        final String path;
        final java.util.Map<String, String> headers;

        Request(String method, String path, java.util.Map<String, String> headers) {
            this.method = method;
            this.path = path;
            this.headers = headers;
        }

        static Request read(InputStream in) throws IOException {
            StringBuilder raw = new StringBuilder();
            int b;
            int total = 0;
            while ((b = in.read()) != -1) {
                raw.append((char) b);
                total++;
                if (total > MAX_HEADER_BYTES) {
                    return null;
                }
                if (raw.length() >= 4 && raw.substring(raw.length() - 4).equals("\r\n\r\n")) {
                    break;
                } else if (raw.length() >= 2 && raw.substring(raw.length() - 2).equals("\n\n")) {
                    break;
                }
            }
            if (total == 0) {
                return null;
            }
            String[] lines = raw.toString().split("\r?\n");
            String requestLine = lines[0].trim();
            if (requestLine.isEmpty()) {
                return null;
            }
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                return null;
            }
            String method = parts[0].toUpperCase();
            String path = parts[1];
            // Strip any query string from the media path.
            int q = path.indexOf('?');
            if (q >= 0) {
                path = path.substring(0, q);
            }
            java.util.Map<String, String> headers = new java.util.HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                String line = lines[i].trim();
                int idx = line.indexOf(':');
                if (idx <= 0) {
                    continue;
                }
                String key = line.substring(0, idx).trim().toLowerCase();
                String value = line.substring(idx + 1).trim();
                headers.put(key, value);
            }
            return new Request(method, path, headers);
        }
    }

    /** A parsed byte range. end < 0 means "to the end of the file". */
    private static final class Range {
        final long start;
        final long end;

        Range(long start, long end) {
            this.start = start;
            this.end = end;
        }

        static Range parse(String header, long length) {
            if (header == null || !header.startsWith("bytes=")) {
                return null;
            }
            String spec = header.substring("bytes=".length()).trim();
            int dash = spec.indexOf('-');
            if (dash < 0) {
                return null;
            }
            String startStr = spec.substring(0, dash).trim();
            String endStr = spec.substring(dash + 1).trim();
            if (startStr.isEmpty()) {
                // suffix range "bytes=-N": last N bytes
                long suffix;
                try {
                    suffix = Long.parseLong(endStr);
                } catch (NumberFormatException e) {
                    return null;
                }
                if (length <= 0) {
                    return null;
                }
                long start = Math.max(0, length - suffix);
                return new Range(start, length - 1);
            }
            long start;
            long end = -1;
            try {
                start = Long.parseLong(startStr);
                if (!endStr.isEmpty()) {
                    end = Long.parseLong(endStr);
                }
            } catch (NumberFormatException e) {
                return null;
            }
            if (start < 0) {
                return null;
            }
            return new Range(start, end);
        }
    }

    @Override
    public String toString() {
        return "DlnaHttpServer{port=" + port + ", fileMode=" + fileMode
                + ", uri=" + (fileMode ? file.getAbsolutePath() : contentUri) + "}";
    }
}
