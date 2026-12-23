package io.github.lincanyitse.telafati.local;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 仅用于单元测试的迷你 RFC 6455 WebSocket 服务端（纯 JDK ServerSocket，零第三方库，绑定 127.0.0.1 随机端口）。 支持 HTTP Upgrade
 * 握手、鉴权头读取、客户端掩码帧解码、 continuation 拼帧、ping/pong、文本与二进制帧收发，用于真打 JDK HttpClient WebSocket 客户端栈。
 */
final class MiniWsServer implements AutoCloseable {

    /** 每条连接的事件回调（测试可自行把状态存入 {@link Connection#attrs}）。 */
    interface Listener {
        void onOpen(Connection conn);

        void onText(Connection conn, String text);

        default void onBinary(Connection conn, byte[] data) {
            // 默认忽略二进制帧
        }

        default void onClosed(Connection conn, int code, String reason) {
            // 默认无需处理关闭事件
        }
    }

    /** 一条已升级的 WebSocket 连接。 */
    static final class Connection {
        final Map<String, Object> attrs = new ConcurrentHashMap<>();
        private final Socket socket;
        private final InputStream in;
        private final OutputStream out;
        private final Object writeLock = new Object();
        private final Map<String, String> headers;
        private final String path;
        private volatile boolean closed;

        Connection(
                Socket socket,
                InputStream in,
                OutputStream out,
                Map<String, String> headers,
                String path) {
            this.socket = socket;
            this.in = in;
            this.out = out;
            this.headers = headers;
            this.path = path;
        }

        Map<String, String> headers() {
            return headers;
        }

        String path() {
            return path;
        }

        void sendText(String text) throws IOException {
            writeFrame(0x1, text.getBytes(StandardCharsets.UTF_8));
        }

        void sendBinary(byte[] data) throws IOException {
            writeFrame(0x2, data);
        }

        void sendClose(int code, String reason) throws IOException {
            byte[] r = reason.getBytes(StandardCharsets.UTF_8);
            byte[] payload = new byte[2 + r.length];
            payload[0] = (byte) ((code >> 8) & 0xFF);
            payload[1] = (byte) (code & 0xFF);
            System.arraycopy(r, 0, payload, 2, r.length);
            writeFrame(0x8, payload);
            try {
                socket.shutdownOutput();
            } catch (IOException ignored) {
                // 对端可能已断开
            }
        }

        void abort() {
            try {
                socket.close();
            } catch (IOException ignored) {
                // 强制断开忽略异常
            }
        }

        private void writeFrame(int opcode, byte[] payload) throws IOException {
            synchronized (writeLock) {
                if (closed) throw new IOException("连接已关闭");
                out.write(0x80 | (opcode & 0x0F));
                int len = payload.length;
                if (len < 126) {
                    out.write(len);
                } else if (len < 65536) {
                    out.write(126);
                    out.write((len >> 8) & 0xFF);
                    out.write(len & 0xFF);
                } else {
                    out.write(127);
                    for (int shift = 56; shift >= 0; shift -= 8) {
                        out.write((int) ((long) len >> shift) & 0xFF);
                    }
                }
                out.write(payload);
                out.flush();
            }
        }
    }

    private final ServerSocket serverSocket;
    private final ExecutorService pool =
            Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "mini-ws-server");
                t.setDaemon(true);
                return t;
            });
    private final Listener listener;
    private final int rejectStatus;
    private final List<Socket> sockets = new ArrayList<>();

    MiniWsServer(Listener listener) throws IOException {
        this(101, listener);
    }

    MiniWsServer(int rejectStatus, Listener listener) throws IOException {
        this.rejectStatus = rejectStatus;
        this.listener = listener;
        this.serverSocket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        Thread acceptor = new Thread(this::acceptLoop, "mini-ws-acceptor");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    int port() {
        return serverSocket.getLocalPort();
    }

    String httpBase() {
        return "http://127.0.0.1:" + port();
    }

    String wsBase() {
        return "ws://127.0.0.1:" + port();
    }

    private void acceptLoop() {
        while (!serverSocket.isClosed()) {
            try {
                Socket s = serverSocket.accept();
                s.setSoTimeout(15000);
                synchronized (sockets) {
                    sockets.add(s);
                }
                pool.submit(() -> handleSocket(s));
            } catch (IOException e) {
                return;
            }
        }
    }

    private void handleSocket(Socket socket) {
        Connection conn = null;
        int closeCode = 1006;
        String closeReason = "";
        try {
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            String requestLine = readLine(in);
            if (requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            String target = parts.length >= 2 ? parts[1] : "/";
            Map<String, String> headers = new HashMap<>();
            String line;
            while (!(line = readLine(in)).isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.put(
                            line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                            line.substring(colon + 1).trim());
                }
            }
            if (rejectStatus != 101) {
                String resp =
                        "HTTP/1.1 "
                                + rejectStatus
                                + " Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
                out.write(resp.getBytes(StandardCharsets.US_ASCII));
                out.flush();
                socket.close();
                return;
            }
            String key = headers.getOrDefault("sec-websocket-key", "");
            String accept =
                    Base64.getEncoder()
                            .encodeToString(
                                    MessageDigest.getInstance("SHA-1")
                                            .digest(
                                                    (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                                                            .getBytes(StandardCharsets.US_ASCII)));
            String resp =
                    "HTTP/1.1 101 Switching Protocols\r\n"
                            + "Upgrade: websocket\r\n"
                            + "Connection: Upgrade\r\n"
                            + "Sec-WebSocket-Accept: "
                            + accept
                            + "\r\n\r\n";
            out.write(resp.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            conn = new Connection(socket, in, out, headers, target);
            Connection activeConn = conn;
            listener.onOpen(activeConn);

            ByteArrayOutputStream frag = new ByteArrayOutputStream();
            int fragOpcode = 0;
            while (!socket.isClosed()) {
                int b0 = in.read();
                if (b0 < 0) break;
                int b1 = in.read();
                if (b1 < 0) break;
                boolean fin = (b0 & 0x80) != 0;
                int opcode = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;
                if (len == 126) len = ((long) readByte(in) << 8) | readByte(in);
                else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | readByte(in);
                }
                if (len > 64 * 1024 * 1024) throw new IOException("frame too large");
                byte[] mask = masked ? readFully(in, 4) : null;
                byte[] payload = readFully(in, (int) len);
                if (mask != null) {
                    for (int i = 0; i < payload.length; i++) {
                        payload[i] = (byte) (payload[i] ^ mask[i % 4]);
                    }
                }

                if (opcode == 0x9) {
                    activeConn.writeFrame(0xA, payload);
                    continue;
                }
                if (opcode == 0xA) continue;
                if (opcode == 0x8) {
                    closeCode =
                            payload.length >= 2
                                    ? ((payload[0] & 0xFF) << 8 | (payload[1] & 0xFF))
                                    : 1000;
                    closeReason =
                            payload.length > 2
                                    ? new String(
                                            payload, 2, payload.length - 2, StandardCharsets.UTF_8)
                                    : "";
                    try {
                        activeConn.writeFrame(0x8, payload);
                    } catch (IOException ignored) {
                        // 对端已关
                    }
                    break;
                }
                if (opcode != 0) fragOpcode = opcode;
                frag.write(payload, 0, payload.length);
                if (fin) {
                    byte[] full = frag.toByteArray();
                    frag.reset();
                    if (fragOpcode == 0x1) {
                        listener.onText(activeConn, new String(full, StandardCharsets.UTF_8));
                    } else if (fragOpcode == 0x2) {
                        listener.onBinary(activeConn, full);
                    }
                }
            }
        } catch (Exception ignored) {
            // 对端 abort / 超时导致的读异常属于断连范畴，统一走 onClosed
        } finally {
            if (conn != null) {
                conn.closed = true;
                try {
                    listener.onClosed(conn, closeCode, closeReason);
                } catch (RuntimeException ignored) {
                    // 测试回调异常不外抛
                }
            }
            try {
                socket.close();
            } catch (IOException ignored) {
                // 忽略关闭异常
            }
        }
    }

    private static int readByte(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) throw new IOException("EOF");
        return b;
    }

    private static byte[] readFully(InputStream in, int n) throws IOException {
        byte[] out = new byte[n];
        int pos = 0;
        while (pos < n) {
            int r = in.read(out, pos, n - pos);
            if (r < 0) throw new IOException("EOF in frame");
            pos += r;
        }
        return out;
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream sb = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') sb.write(c);
        }
        return sb.toString(StandardCharsets.UTF_8);
    }

    @Override
    public void close() {
        try {
            serverSocket.close();
        } catch (IOException ignored) {
            // 忽略关闭异常
        }
        synchronized (sockets) {
            for (Socket s : sockets) {
                try {
                    s.close();
                } catch (IOException ignored) {
                    // 忽略关闭异常
                }
            }
        }
        pool.shutdownNow();
    }
}
