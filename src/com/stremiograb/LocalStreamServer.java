package com.stremiograb;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLEncoder;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

/**
 * Tiny loopback HTTP server that streams a local file (with HTTP Range support) so
 * Stremio's built-in ExoPlayer — which takes a URL — can play files on this device.
 */
public final class LocalStreamServer {
    private static final Object LOCK = new Object();
    private static ServerSocket serverSocket;
    private static int port = -1;
    private static final Map<String, File> FILES =
            new LinkedHashMap<String, File>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, File> eldest) {
                    return size() > 200; // a video plus all of its subtitles, several times over
                }
            };
    private static final Random RANDOM = new Random();
    private static volatile long lastRequestAt = 0;

    private LocalStreamServer() {
    }

    public static long getLastRequestAt() {
        return lastRequestAt;
    }

    /** Registers a file and returns an http://127.0.0.1 URL that streams it. */
    public static String publish(File file) throws IOException {
        return publish(file, file.getName());
    }

    /** As above, with a different file name at the end of the URL. */
    public static String publish(File file, String urlName) throws IOException {
        synchronized (LOCK) {
            if (serverSocket == null || serverSocket.isClosed()) {
                ServerSocket ss = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
                serverSocket = ss;
                port = ss.getLocalPort();
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        acceptLoop();
                    }
                }, "local-stream-accept");
                t.setDaemon(true);
                t.start();
            }
            StringBuilder tok = new StringBuilder();
            tok.append(Long.toHexString(System.nanoTime()));
            tok.append(Long.toHexString(RANDOM.nextLong() & Long.MAX_VALUE));
            String token = tok.toString();
            FILES.put(token, file);
            String name = URLEncoder.encode(urlName, "UTF-8").replace("+", "%20");
            lastRequestAt = System.currentTimeMillis();
            return "http://127.0.0.1:" + port + "/stream/" + token + "/" + name;
        }
    }

    private static void acceptLoop() {
        while (true) {
            final ServerSocket ss;
            synchronized (LOCK) {
                ss = serverSocket;
            }
            if (ss == null || ss.isClosed()) return;
            try {
                final Socket s = ss.accept();
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        handle(s);
                    }
                }, "local-stream-conn");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                synchronized (LOCK) {
                    if (serverSocket != null && serverSocket.isClosed()) return;
                }
            }
        }
    }

    private static void sendStatus(OutputStream out, int code, String reason, String extraHeaders)
            throws IOException {
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
        if (extraHeaders != null) h.append(extraHeaders);
        h.append("Content-Length: 0\r\nConnection: close\r\n\r\n");
        out.write(h.toString().getBytes("US-ASCII"));
        out.flush();
    }

    private static void handle(Socket s) {
        try {
            s.setSoTimeout(20000);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();

            // Read request head (until CRLFCRLF).
            ByteArrayOutputStream headBuf = new ByteArrayOutputStream();
            int state = 0;
            while (true) {
                int c = in.read();
                if (c < 0) return;
                headBuf.write(c);
                if (state == 0 && c == '\r') state = 1;
                else if (state == 1 && c == '\n') state = 2;
                else if (state == 2 && c == '\r') state = 3;
                else if (state == 3 && c == '\n') break;
                else state = (c == '\r') ? 1 : 0;
                if (headBuf.size() > 16384) return;
            }
            String head = headBuf.toString("UTF-8");
            String[] lines = head.split("\r\n");
            if (lines.length == 0) return;
            String[] parts = lines[0].split(" ");
            if (parts.length < 2) return;
            String method = parts[0];
            String path = parts[1];
            String range = null;
            for (int i = 1; i < lines.length; i++) {
                int c = lines[i].indexOf(':');
                if (c > 0) {
                    String h = lines[i].substring(0, c).trim();
                    if (h.equalsIgnoreCase("range")) range = lines[i].substring(c + 1).trim();
                }
            }
            lastRequestAt = System.currentTimeMillis();

            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);
            if (!path.startsWith("/stream/")) {
                sendStatus(out, 404, "Not Found", null);
                return;
            }
            String rest = path.substring("/stream/".length());
            int slash = rest.indexOf('/');
            String token = slash >= 0 ? rest.substring(0, slash) : rest;
            File f;
            synchronized (LOCK) {
                f = FILES.get(token);
            }
            if (f == null || !f.isFile()) {
                sendStatus(out, 404, "Not Found", null);
                return;
            }
            long total = f.length();
            long start = 0;
            long end = total - 1;
            boolean partial = false;
            if (range != null && range.startsWith("bytes=")) {
                String r = range.substring(6).trim();
                int dash = r.indexOf('-');
                if (dash >= 0) {
                    try {
                        String a = r.substring(0, dash).trim();
                        String b = r.substring(dash + 1).trim();
                        if (a.isEmpty() && !b.isEmpty()) {
                            long suffix = Long.parseLong(b);
                            start = Math.max(0, total - suffix);
                        } else if (!a.isEmpty()) {
                            start = Long.parseLong(a);
                            if (!b.isEmpty()) end = Math.min(Long.parseLong(b), total - 1);
                        }
                        if (start < 0 || start > end || start >= total) {
                            sendStatus(out, 416, "Range Not Satisfiable",
                                    "Content-Range: bytes */" + total + "\r\n");
                            return;
                        }
                        partial = true;
                    } catch (Exception ignored) {
                    }
                }
            }
            long len = Math.max(0, end - start + 1);
            StringBuilder h = new StringBuilder();
            h.append("HTTP/1.1 ").append(partial ? "206 Partial Content" : "200 OK").append("\r\n");
            h.append("Content-Type: ").append(LocalFileProvider.mimeTypeFor(f)).append("\r\n");
            h.append("Accept-Ranges: bytes\r\n");
            if (partial) {
                h.append("Content-Range: bytes ").append(start).append('-').append(end)
                        .append('/').append(total).append("\r\n");
            }
            h.append("Content-Length: ").append(len).append("\r\n");
            h.append("Connection: close\r\n\r\n");
            out.write(h.toString().getBytes("US-ASCII"));
            out.flush();
            if ("HEAD".equalsIgnoreCase(method)) return;

            RandomAccessFile raf = new RandomAccessFile(f, "r");
            try {
                raf.seek(start);
                byte[] buf = new byte[262144];
                long remaining = len;
                while (remaining > 0) {
                    int want = (int) Math.min(buf.length, remaining);
                    int n = raf.read(buf, 0, want);
                    if (n <= 0) break;
                    out.write(buf, 0, n);
                    remaining -= n;
                    lastRequestAt = System.currentTimeMillis();
                }
                out.flush();
            } finally {
                try {
                    raf.close();
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        } finally {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }
}
