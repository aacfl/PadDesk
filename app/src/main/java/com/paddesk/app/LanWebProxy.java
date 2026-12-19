package com.paddesk.app;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Loopback reverse proxy for a third-party LAN web app (e.g. Macro Deck web client).
 * Serving it from 127.0.0.1 makes the page same-site with the PadDesk shell so its
 * SameSite=Strict refresh cookie is accepted and persists, and it works around CORS.
 * Only plain HTTP and WebSocket upgrades are supported; the target is validated by LocalServer.
 */
public final class LanWebProxy {
    private static final String TAG = "PadDeskProxy";

    private final String moduleId;
    private volatile String targetHost;
    private volatile int targetPort;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private volatile boolean running;

    public LanWebProxy(String moduleId, String host, int port) {
        this.moduleId = moduleId;
        this.targetHost = host;
        this.targetPort = port;
    }

    public synchronized void setTarget(String host, int port) {
        this.targetHost = host;
        this.targetPort = port;
    }

    public void start() throws Exception {
        // Prefer a stable loopback port per module so page localStorage (preferences, client id,
        // icon cache) survives restarts; fall back to an ephemeral port if it is taken.
        int preferred = 45900 + (Math.abs(moduleId.hashCode()) % 80);
        try {
            serverSocket = new ServerSocket(preferred, 50, InetAddress.getByName("127.0.0.1"));
        } catch (Exception e) {
            serverSocket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        }
        running = true;
        acceptThread = new Thread(() -> {
            while (running) {
                try {
                    final Socket client = serverSocket.accept();
                    Thread t = new Thread(() -> handle(client), "PadDeskProxyConn");
                    t.setDaemon(true);
                    t.start();
                } catch (Exception e) {
                    if (running) LogService.w(TAG, "accept failed: " + e.getMessage());
                }
            }
        }, "PadDeskProxyAccept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        LogService.i(TAG, "proxy for " + moduleId + " on " + getOrigin());
    }

    public int getPort() {
        return serverSocket != null ? serverSocket.getLocalPort() : 0;
    }

    public String getOrigin() {
        return "http://127.0.0.1:" + getPort();
    }

    public void stop() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (Exception ignored) {
        }
    }

    private void handle(Socket client) {
        Socket upstream = null;
        try {
            client.setSoTimeout(30000);
            client.setTcpNoDelay(true);
            InputStream cin = new BufferedInputStream(client.getInputStream());
            OutputStream cout = client.getOutputStream();

            String requestLine = readLine(cin);
            if (requestLine == null || requestLine.isEmpty()) return;
            List<String> headers = new ArrayList<>();
            String line;
            while ((line = readLine(cin)) != null && !line.isEmpty()) headers.add(line);

            String method = requestLine.split(" ")[0];
            boolean isUpgrade = false;
            long contentLength = -1;
            boolean chunkedRequest = false;
            for (String h : headers) {
                int colon = h.indexOf(':');
                if (colon <= 0) continue;
                String name = h.substring(0, colon).trim().toLowerCase();
                String value = h.substring(colon + 1).trim();
                if ("upgrade".equals(name) && "websocket".equalsIgnoreCase(value)) isUpgrade = true;
                if ("content-length".equals(name)) {
                    try { contentLength = Long.parseLong(value); } catch (Exception ignored) {}
                }
                if ("transfer-encoding".equals(name) && value.toLowerCase().contains("chunked")) chunkedRequest = true;
            }

            String host = targetHost;
            int port = targetPort;
            upstream = new Socket();
            upstream.setTcpNoDelay(true);
            upstream.connect(new InetSocketAddress(host, port), 8000);
            upstream.setSoTimeout(0);
            InputStream uin = new BufferedInputStream(upstream.getInputStream());
            OutputStream uout = upstream.getOutputStream();

            StringBuilder req = new StringBuilder();
            req.append(requestLine).append("\r\n");
            for (String h : headers) {
                int colon = h.indexOf(':');
                if (colon <= 0) continue;
                String name = h.substring(0, colon).trim();
                String lname = name.toLowerCase();
                String value = h.substring(colon + 1).trim();
                if ("host".equals(lname)) {
                    req.append("Host: ").append(host).append(':').append(port).append("\r\n");
                } else if ("origin".equals(lname)) {
                    req.append("Origin: http://").append(host).append(':').append(port).append("\r\n");
                } else if ("referer".equals(lname)) {
                    String replaced = value;
                    int scheme = replaced.indexOf("://");
                    if (scheme >= 0) {
                        int slash = replaced.indexOf('/', scheme + 3);
                        replaced = "http://" + host + ":" + port + (slash >= 0 ? replaced.substring(slash) : "/");
                    }
                    req.append("Referer: ").append(replaced).append("\r\n");
                } else if ("connection".equals(lname) || "proxy-connection".equals(lname)) {
                    if (isUpgrade) req.append("Connection: Upgrade\r\n");
                    else req.append("Connection: close\r\n");
                } else if ("accept-encoding".equals(lname)) {
                    // keep as-is; Gecko handles compressed responses transparently
                    req.append(h).append("\r\n");
                } else {
                    req.append(h).append("\r\n");
                }
            }
            req.append("\r\n");
            uout.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
            uout.flush();

            if (chunkedRequest) {
                forwardChunked(cin, uout);
            } else if (contentLength > 0) {
                copyN(cin, uout, contentLength);
            }
            uout.flush();

            String statusLine = readLine(uin);
            if (statusLine == null) return;
            int status = parseStatus(statusLine);
            List<String> respHeaders = new ArrayList<>();
            while ((line = readLine(uin)) != null && !line.isEmpty()) respHeaders.add(line);

            String contentType = "";
            String contentEncoding = "";
            long respLength = -1;
            for (String h : respHeaders) {
                int colon = h.indexOf(':');
                if (colon <= 0) continue;
                String lname = h.substring(0, colon).trim().toLowerCase();
                String value = h.substring(colon + 1).trim();
                if ("content-type".equals(lname)) contentType = value.toLowerCase();
                else if ("content-encoding".equals(lname)) contentEncoding = value.toLowerCase();
                else if ("content-length".equals(lname)) {
                    try { respLength = Long.parseLong(value); } catch (Exception ignored) {}
                }
            }

            // Default the web client to simple rendering on this old tablet (it drops shadows,
            // animations and the history graph); a user choice saved in localStorage wins.
            boolean injectSimple = status == 200 && contentType.contains("text/html")
                    && (contentEncoding.isEmpty() || "identity".equals(contentEncoding))
                    && respLength >= 0 && respLength <= 2 * 1024 * 1024;
            if (injectSimple) {
                byte[] body = new byte[(int) respLength];
                int off = 0;
                while (off < body.length) {
                    int n = uin.read(body, off, body.length - off);
                    if (n == -1) break;
                    off += n;
                }
                String html = new String(body, 0, off, StandardCharsets.UTF_8);
                String inject = "<script>try{if(!localStorage.getItem(\"macro-deck.rendering-mode\"))localStorage.setItem(\"macro-deck.rendering-mode\",\"simple\");}catch(e){}</script>";
                int head = html.toLowerCase().indexOf("</head>");
                if (head >= 0) html = html.substring(0, head) + inject + html.substring(head);
                else html = inject + html;
                byte[] outBytes = html.getBytes(StandardCharsets.UTF_8);
                StringBuilder resp = new StringBuilder();
                resp.append(statusLine).append("\r\n");
                for (String h : respHeaders) {
                    int colon = h.indexOf(':');
                    if (colon <= 0) continue;
                    String lname = h.substring(0, colon).trim().toLowerCase();
                    if ("connection".equals(lname)) resp.append("Connection: close\r\n");
                    else if ("content-length".equals(lname)) resp.append("Content-Length: ").append(outBytes.length).append("\r\n");
                    else resp.append(h).append("\r\n");
                }
                resp.append("\r\n");
                cout.write(resp.toString().getBytes(StandardCharsets.ISO_8859_1));
                cout.write(outBytes);
                cout.flush();
                return;
            }

            StringBuilder resp = new StringBuilder();
            resp.append(statusLine).append("\r\n");
            for (String h : respHeaders) {
                int colon = h.indexOf(':');
                if (colon <= 0) continue;
                String lname = h.substring(0, colon).trim().toLowerCase();
                if ("connection".equals(lname)) {
                    if (status == 101) resp.append(h).append("\r\n");
                    else resp.append("Connection: close\r\n");
                } else {
                    resp.append(h).append("\r\n");
                }
            }
            resp.append("\r\n");
            cout.write(resp.toString().getBytes(StandardCharsets.ISO_8859_1));
            cout.flush();

            if (status == 101) {
                client.setSoTimeout(0);
                tunnel(cin, cout, uin, uout);
            } else {
                byte[] buf = new byte[16384];
                int n;
                while ((n = uin.read(buf)) != -1) {
                    cout.write(buf, 0, n);
                    cout.flush();
                }
            }
        } catch (Exception e) {
            LogService.w(TAG, "proxy error: " + e.getMessage());
        } finally {
            try { if (upstream != null) upstream.close(); } catch (Exception ignored) {}
            try { client.close(); } catch (Exception ignored) {}
        }
    }

    private void tunnel(InputStream cin, OutputStream cout, InputStream uin, OutputStream uout) {
        Thread up = new Thread(() -> {
            try {
                byte[] buf = new byte[16384];
                int n;
                while ((n = cin.read(buf)) != -1) {
                    uout.write(buf, 0, n);
                    uout.flush();
                }
            } catch (Exception ignored) {
            } finally {
                try { uout.close(); } catch (Exception ignored) {}
            }
        }, "PadDeskProxyUp");
        up.setDaemon(true);
        up.start();
        try {
            byte[] buf = new byte[16384];
            int n;
            while ((n = uin.read(buf)) != -1) {
                cout.write(buf, 0, n);
                cout.flush();
            }
        } catch (Exception ignored) {
        } finally {
            try { cout.close(); } catch (Exception ignored) {}
        }
    }

    private static void copyN(InputStream in, OutputStream out, long length) throws IOException {
        byte[] buf = new byte[16384];
        long left = length;
        while (left > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (n == -1) break;
            out.write(buf, 0, n);
            left -= n;
        }
    }

    private static void forwardChunked(InputStream in, OutputStream out) throws IOException {
        while (true) {
            String sizeLine = readLine(in);
            if (sizeLine == null) return;
            out.write((sizeLine + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            String hex = sizeLine.trim();
            int semi = hex.indexOf(';');
            if (semi >= 0) hex = hex.substring(0, semi);
            long size;
            try { size = Long.parseLong(hex.trim(), 16); } catch (Exception e) { return; }
            if (size == 0) {
                String trailer;
                while ((trailer = readLine(in)) != null && !trailer.isEmpty()) {
                    out.write((trailer + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                }
                out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
                return;
            }
            copyN(in, out, size);
            readLine(in); // trailing CRLF
            out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
        }
    }

    private static int parseStatus(String statusLine) {
        try {
            String[] parts = statusLine.split(" ");
            return parts.length >= 2 ? Integer.parseInt(parts[1]) : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') buf.write(b);
        }
        if (b == -1 && buf.size() == 0) return null;
        return new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
    }
}
