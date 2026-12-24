package io.github.lincanyitse.telafati.mqtt.broker;

import io.github.lincanyitse.telafati.mqtt.ConfirmStatus;
import io.github.lincanyitse.telafati.mqtt.MqttTopics;
import io.github.lincanyitse.telafati.mqtt.codec.MqttPacket;
import io.github.lincanyitse.telafati.mqtt.codec.MqttPacketCodec;
import io.github.lincanyitse.telafati.mqtt.codec.MqttProtocolException;
import io.github.lincanyitse.telafati.mqtt.codec.UnsupportedMqttVersionException;
import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 纯 JDK 实现的 MQTT 3.1.1 内嵌 Broker（内存会话模型，不支持跨连接离线会话恢复）。 网络读写基于虚拟线程与阻塞 Socket，零第三方依赖； 同 clientId
 * 重连自动接管旧连接，支持 QoS 0/1/2 确认、KeepAlive 超时（1.5 倍）、遗嘱与可插拔认证/订阅仓储。
 */
public final class MqttServer implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(MqttServer.class.getName());
    private static final long KEEP_ALIVE_TIMEOUT_MS_PER_SECOND = 1500L;

    private final MqttBrokerConfig config;
    private final ClientRepository clientRepository;
    private final SubscribeRepository subscribeRepository;
    private final List<MqttServerListener> listeners = new CopyOnWriteArrayList<>();
    private final ConcurrentMap<String, ClientConnection> sessionsByClientId =
            new ConcurrentHashMap<>();
    private final Set<ClientConnection> liveConnections = ConcurrentHashMap.newKeySet();

    private volatile boolean running;
    private ServerSocket serverSocket;
    private ExecutorService executor;
    private Thread acceptThread;

    /**
     * 使用默认内存仓储创建 Broker。
     *
     * @param config Broker 配置（{@code null} 取默认配置）
     */
    public MqttServer(MqttBrokerConfig config) {
        this(config, null, null);
    }

    /**
     * 使用自定义仓储创建 Broker。
     *
     * @param config Broker 配置（{@code null} 取默认配置）
     * @param clientRepository 客户端仓储（{@code null} 使用内存实现）
     * @param subscribeRepository 订阅仓储（{@code null} 使用内存实现）
     */
    public MqttServer(
            MqttBrokerConfig config,
            ClientRepository clientRepository,
            SubscribeRepository subscribeRepository) {
        this.config = config == null ? MqttBrokerConfig.defaults() : config;
        this.clientRepository =
                clientRepository == null ? new InMemoryClientRepository() : clientRepository;
        this.subscribeRepository =
                subscribeRepository == null
                        ? new InMemorySubscribeRepository()
                        : subscribeRepository;
    }

    /**
     * 追加事件监听器（在 start 前后均可调用）。
     *
     * @param listener 监听器（{@code null} 忽略）
     */
    public void addListener(MqttServerListener listener) {
        if (listener != null) listeners.add(listener);
    }

    /**
     * 移除事件监听器。
     *
     * @param listener 监听器
     */
    public void removeListener(MqttServerListener listener) {
        if (listener != null) listeners.remove(listener);
    }

    /** 启动 TCP 监听（幂等）。 */
    public synchronized void start() {
        if (running) return;
        try {
            serverSocket = new ServerSocket();
            serverSocket.setReuseAddress(true);
            serverSocket.bind(new InetSocketAddress(config.bindAddress(), config.port()));
        } catch (IOException e) {
            closeQuietly(serverSocket);
            serverSocket = null;
            throw new IllegalStateException(
                    "MQTT Broker 绑定失败: " + config.bindAddress() + ":" + config.port(), e);
        }
        executor =
                Executors.newThreadPerTaskExecutor(
                        Thread.ofVirtual().name("tela-mqtt-conn-", 0).factory());
        running = true;
        acceptThread = Thread.ofVirtual().name("tela-mqtt-accept").start(this::acceptLoop);
        LOG.log(
                System.Logger.Level.INFO,
                "MQTT 3.1.1 Broker 已启动，监听 " + config.bindAddress() + ":" + port());
    }

    /**
     * @return 实际监听的 TCP 端口（未启动返回 -1）
     */
    public int port() {
        ServerSocket ss = serverSocket;
        return ss == null ? -1 : ss.getLocalPort();
    }

    /**
     * @return 已完成 CONNECT 握手的活跃会话数
     */
    public int sessionCount() {
        return sessionsByClientId.size();
    }

    /**
     * @return 是否处于运行状态
     */
    public boolean isRunning() {
        return running;
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket socket = serverSocket.accept();
                if (liveConnections.size() >= config.maxConnections()) {
                    closeQuietly(socket);
                    continue;
                }
                try {
                    socket.setTcpNoDelay(true);
                    socket.setKeepAlive(true);
                    socket.setSoTimeout(config.connectTimeoutMillis());
                } catch (SocketException e) {
                    closeQuietly(socket);
                    continue;
                }
                ClientConnection conn = new ClientConnection(socket);
                liveConnections.add(conn);
                ExecutorService ex = executor;
                if (ex == null || ex.isShutdown()) {
                    liveConnections.remove(conn);
                    closeQuietly(socket);
                    return;
                }
                ex.submit(conn::run);
            } catch (SocketException e) {
                if (!running) return;
                LOG.log(System.Logger.Level.WARNING, "MQTT accept 异常: " + e.getMessage());
            } catch (IOException e) {
                if (!running) return;
                LOG.log(System.Logger.Level.WARNING, "MQTT accept IO 异常: " + e.getMessage());
            }
        }
    }

    @Override
    public void close() {
        List<ClientConnection> toClose;
        synchronized (this) {
            if (!running && serverSocket == null) return;
            running = false;
            closeQuietly(serverSocket);
            serverSocket = null;
            toClose = List.copyOf(liveConnections);
        }
        // 服务端主动停机不触发遗嘱发布
        for (ClientConnection c : toClose) c.serverShutdownClose();
        liveConnections.clear();
        sessionsByClientId.clear();
        ExecutorService ex = executor;
        if (ex != null) ex.shutdownNow();
        Thread t = acceptThread;
        if (t != null) t.interrupt();
        acceptThread = null;
    }

    private void routePublish(String topic, byte[] payload, int qos, boolean retainFlag) {
        List<SubscribeRepository.TopicMatch> targets;
        try {
            targets = subscribeRepository.matches(topic, qos);
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "订阅路由查询异常: " + e.getMessage());
            return;
        }
        for (SubscribeRepository.TopicMatch m : targets) {
            ClientConnection target = sessionsByClientId.get(m.clientId());
            if (target != null && !target.closed.get()) {
                // MQTT-3.3.1-9：因既有订阅匹配而转发时 RETAIN 标志置 0
                target.sendPublish(topic, payload, m.qos(), false);
            }
        }
    }

    private void publishWill(MqttPacket.Will will) {
        if (will != null) {
            routePublish(will.topic(), will.payload(), will.qos(), will.retain());
        }
    }

    private static void closeQuietly(AutoCloseable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Exception ignored) {
                // 关闭阶段忽略清理异常
            }
        }
    }

    private final class ClientConnection implements MqttSession.Transport {
        private final Socket socket;
        private final ReentrantLock writeLock = new ReentrantLock();
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicBoolean gracefulDisconnect = new AtomicBoolean(false);
        private final AtomicInteger packetIdSeq = new AtomicInteger(0);
        private final ConcurrentMap<Integer, ConfirmStatus> outboundInflight =
                new ConcurrentHashMap<>();
        private final ConcurrentMap<Integer, Long> outboundInflightSince =
                new ConcurrentHashMap<>();
        private final ConcurrentMap<Integer, MqttPacket.Publish> outboundInflightPackets =
                new ConcurrentHashMap<>();
        private final ConcurrentMap<Integer, MqttPacket.Publish> inboundQos2 =
                new ConcurrentHashMap<>();

        private volatile String clientId;
        private volatile MqttPacket.Will will;
        private volatile MqttSession sessionHandle;
        private volatile boolean superseded;
        private volatile boolean cleanupDone;
        private InputStream in;
        private OutputStream out;

        ClientConnection(Socket socket) {
            this.socket = socket;
        }

        void run() {
            try {
                in = new BufferedInputStream(socket.getInputStream(), 8192);
                out = socket.getOutputStream();
                handleSession();
            } catch (EOFException e) {
                LOG.log(System.Logger.Level.DEBUG, "MQTT 帧中途 EOF: " + e.getMessage());
            } catch (SocketTimeoutException e) {
                LOG.log(System.Logger.Level.DEBUG, "MQTT KeepAlive 读超时，关闭连接");
            } catch (SocketException e) {
                LOG.log(
                        System.Logger.Level.DEBUG,
                        "MQTT Socket 断开: " + String.valueOf(e.getMessage()));
            } catch (MqttProtocolException e) {
                LOG.log(System.Logger.Level.WARNING, "MQTT 协议错误关闭连接: " + e.getMessage());
            } catch (IOException e) {
                LOG.log(System.Logger.Level.DEBUG, "MQTT IO 异常: " + e.getMessage());
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "MQTT 连接未预期异常: " + e.toString());
            } finally {
                cleanup();
            }
        }

        private void handleSession() throws IOException {
            MqttPacket first;
            try {
                first = MqttPacketCodec.decode(in, config.maxPacketSize());
            } catch (UnsupportedMqttVersionException e) {
                writePacket(new MqttPacket.ConnAck(false, 1));
                return;
            }
            if (first == null) return;
            if (!(first instanceof MqttPacket.Connect connect)) {
                throw new MqttProtocolException(
                        "首帧必须是 CONNECT，收到: " + first.getClass().getSimpleName());
            }

            String cid = connect.clientId();
            if (cid.isEmpty()) {
                if (!connect.cleanSession()) {
                    writePacket(new MqttPacket.ConnAck(false, 2));
                    return;
                }
                cid = "srv_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            }

            MqttAuthContext authCtx =
                    new MqttAuthContext(
                            cid,
                            connect.username(),
                            connect.password(),
                            (InetSocketAddress) socket.getRemoteSocketAddress());
            MqttAuthResult auth;
            try {
                auth = config.authenticator().authenticate(authCtx);
                if (auth == null) auth = MqttAuthResult.reject(5, "认证器返回 null");
            } catch (RuntimeException e) {
                auth = MqttAuthResult.reject(5, "认证器执行异常");
            }
            if (!auth.allowed()) {
                writePacket(new MqttPacket.ConnAck(false, auth.returnCode()));
                LOG.log(
                        System.Logger.Level.WARNING,
                        "MQTT 认证拒绝 clientId=" + cid + ": " + auth.reason());
                return;
            }

            // 原子接管同 clientId 旧会话，旧会话 identity-remove 不会误删本会话
            ClientConnection self = this;
            sessionsByClientId.compute(
                    cid,
                    (k, old) -> {
                        if (old != null) {
                            old.superseded = true;
                            old.closeSocketOnly();
                        }
                        return self;
                    });
            // 内存会话模型不做跨连接会话恢复；清理旧订阅后由新连接重新订阅
            subscribeRepository.clearClient(cid);

            this.clientId = cid;
            this.will = connect.will();
            int keepAlive = connect.keepAlive();
            socket.setSoTimeout(
                    keepAlive > 0
                            ? (int)
                                    Math.min(
                                            Integer.MAX_VALUE,
                                            keepAlive * KEEP_ALIVE_TIMEOUT_MS_PER_SECOND)
                            : 0);
            writePacket(new MqttPacket.ConnAck(false, 0));

            this.sessionHandle =
                    new MqttSession(
                            cid,
                            (InetSocketAddress) socket.getRemoteSocketAddress(),
                            (InetSocketAddress) socket.getLocalSocketAddress(),
                            this);
            clientRepository.onConnect(sessionHandle);
            notifyOpened(sessionHandle);

            while (!closed.get()) {
                MqttPacket packet = MqttPacketCodec.decode(in, config.maxPacketSize());
                if (packet == null) break;
                if (!dispatch(packet)) break;
            }
        }

        private boolean dispatch(MqttPacket packet) throws IOException {
            if (packet instanceof MqttPacket.PingReq) {
                writePacket(new MqttPacket.PingResp());
                return true;
            }
            if (packet instanceof MqttPacket.Disconnect) {
                gracefulDisconnect.set(true);
                return false;
            }
            if (packet instanceof MqttPacket.Publish pub) {
                handleInboundPublish(pub);
                return true;
            }
            if (packet instanceof MqttPacket.Ack ack) {
                handleInboundAck(ack);
                return true;
            }
            if (packet instanceof MqttPacket.Subscribe sub) {
                List<Integer> codes = subscribeRepository.subscribe(clientId, sub.subscriptions());
                // 防御自定义仓储返回长度不一致导致协议畸形
                List<Integer> safeCodes = normalizeCodes(codes, sub.subscriptions().size());
                writePacket(new MqttPacket.SubAck(sub.packetId(), safeCodes));
                return true;
            }
            if (packet instanceof MqttPacket.Unsubscribe unsub) {
                subscribeRepository.unsubscribe(clientId, unsub.topics());
                writePacket(new MqttPacket.UnsubAck(unsub.packetId()));
                return true;
            }
            throw new MqttProtocolException(
                    "Broker 收到非法方向或重复报文: " + packet.getClass().getSimpleName());
        }

        private List<Integer> normalizeCodes(List<Integer> codes, int expected) {
            if (codes != null && codes.size() == expected) return codes;
            List<Integer> fixed = new ArrayList<>(expected);
            for (int i = 0; i < expected; i++) {
                Integer c =
                        codes != null && i < codes.size()
                                ? codes.get(i)
                                : MqttPacketCodec.SUBACK_FAILURE;
                fixed.add(c != null ? c : MqttPacketCodec.SUBACK_FAILURE);
            }
            return fixed;
        }

        private void handleInboundPublish(MqttPacket.Publish pub) throws IOException {
            switch (pub.qos()) {
                case 0 -> deliverInbound(pub);
                case 1 -> {
                    writePacket(MqttPacket.Ack.pubAck(pub.packetId()));
                    deliverInbound(pub);
                }
                case 2 -> {
                    inboundQos2.putIfAbsent(pub.packetId(), pub);
                    writePacket(MqttPacket.Ack.pubRec(pub.packetId()));
                }
                default -> throw new MqttProtocolException("非法 QoS: " + pub.qos());
            }
        }

        private void deliverInbound(MqttPacket.Publish pub) {
            routePublish(pub.topic(), pub.payload(), pub.qos(), pub.retain());
            MqttSession sh = sessionHandle;
            if (sh != null) {
                for (MqttServerListener l : listeners) {
                    try {
                        l.onPublish(sh, pub);
                    } catch (RuntimeException e) {
                        LOG.log(System.Logger.Level.WARNING, "onPublish 监听器异常: " + e.toString());
                    }
                }
            }
        }

        private void handleInboundAck(MqttPacket.Ack ack) throws IOException {
            int pid = ack.packetId();
            switch (ack.type()) {
                case PUBACK -> {
                    outboundInflight.remove(pid);
                    outboundInflightSince.remove(pid);
                    outboundInflightPackets.remove(pid);
                }
                case PUBREC -> {
                    if (outboundInflight.remove(pid) != null) {
                        outboundInflightSince.remove(pid);
                        outboundInflightPackets.remove(pid);
                        writePacket(MqttPacket.Ack.pubRel(pid));
                    }
                }
                case PUBREL -> {
                    MqttPacket.Publish stored = inboundQos2.remove(pid);
                    writePacket(MqttPacket.Ack.pubComp(pid));
                    if (stored != null) deliverInbound(stored);
                }
                case PUBCOMP -> {
                    outboundInflight.remove(pid);
                    outboundInflightSince.remove(pid);
                    outboundInflightPackets.remove(pid);
                }
                default -> throw new MqttProtocolException("非法 ACK 类型: " + ack.type());
            }
        }

        private boolean sendPublish(String topic, byte[] payload, int qos, boolean retain) {
            if (closed.get() || !MqttTopics.isValidPublishTopic(topic) || qos < 0 || qos > 2) {
                return false;
            }
            if (qos > 0) evictExpiredInflight();
            int pid = qos > 0 ? allocatePacketId() : 0;
            if (qos > 0 && pid <= 0) {
                LOG.log(System.Logger.Level.WARNING, "MQTT 客户端在途消息过多，关闭连接: " + clientId);
                closeSocketOnly();
                return false;
            }
            MqttPacket.Publish pkt =
                    new MqttPacket.Publish(topic, payload, qos, pid, false, retain);
            if (qos > 0) {
                outboundInflight.put(pid, ConfirmStatus.PUBLISH);
                outboundInflightSince.put(pid, System.currentTimeMillis());
                outboundInflightPackets.put(pid, pkt);
            }
            try {
                writePacket(pkt);
                return true;
            } catch (IOException e) {
                if (pid > 0) {
                    outboundInflight.remove(pid);
                    outboundInflightSince.remove(pid);
                    outboundInflightPackets.remove(pid);
                }
                closeSocketOnly();
                return false;
            }
        }

        private void evictExpiredInflight() {
            long now = System.currentTimeMillis();
            for (Map.Entry<Integer, Long> e : outboundInflightSince.entrySet()) {
                if (now - e.getValue() < 60_000L) continue;
                MqttPacket.Publish pkt = outboundInflightPackets.remove(e.getKey());
                outboundInflight.remove(e.getKey());
                if (outboundInflightSince.remove(e.getKey(), e.getValue()) && pkt != null) {
                    try {
                        writePacket(
                                new MqttPacket.Publish(
                                        pkt.topic(),
                                        pkt.payload(),
                                        pkt.qos(),
                                        pkt.packetId(),
                                        true,
                                        pkt.retain()));
                    } catch (IOException ignored) {
                        // 连接已关闭，下一次清理即可
                    }
                }
            }
        }

        private int allocatePacketId() {
            for (int i = 0; i < 0xFFFF; i++) {
                int next = packetIdSeq.updateAndGet(v -> v >= 0xFFFF ? 1 : v + 1);
                if (!outboundInflight.containsKey(next)) return next;
            }
            return -1;
        }

        private void writePacket(MqttPacket packet) throws IOException {
            byte[] bytes = MqttPacketCodec.encode(packet);
            writeLock.lock();
            try {
                if (closed.get() || socket.isClosed()) throw new SocketException("连接已关闭");
                out.write(bytes);
                out.flush();
            } finally {
                writeLock.unlock();
            }
        }

        @Override
        public boolean publishToClient(String topic, byte[] payload, int qos, boolean retain) {
            return sendPublish(topic, payload, qos, retain);
        }

        @Override
        public boolean isAlive() {
            return !closed.get() && !socket.isClosed() && clientId != null;
        }

        @Override
        public void closeByServer() {
            closeSocketOnly();
        }

        void closeSocketOnly() {
            closed.set(true);
            closeQuietly(socket);
        }

        void serverShutdownClose() {
            superseded = true;
            closeSocketOnly();
        }

        private void cleanup() {
            if (cleanupDone) return;
            synchronized (this) {
                if (cleanupDone) return;
                cleanupDone = true;
            }
            closeSocketOnly();
            outboundInflight.clear();
            outboundInflightSince.clear();
            outboundInflightPackets.clear();
            inboundQos2.clear();

            boolean fireWill =
                    !gracefulDisconnect.get()
                            && !superseded
                            && running
                            && clientId != null
                            && will != null;

            if (clientId != null) {
                boolean ownerRemoved = sessionsByClientId.remove(clientId, this);
                if (ownerRemoved) {
                    subscribeRepository.clearClient(clientId);
                }
            }
            liveConnections.remove(this);
            MqttSession sh = sessionHandle;
            if (sh != null) {
                try {
                    clientRepository.onDisconnect(sh);
                } catch (RuntimeException e) {
                    LOG.log(
                            System.Logger.Level.WARNING,
                            "clientRepository.onDisconnect 异常: " + e.toString());
                }
                for (MqttServerListener l : listeners) {
                    try {
                        l.onSessionClosed(sh);
                    } catch (RuntimeException e) {
                        LOG.log(
                                System.Logger.Level.WARNING,
                                "onSessionClosed 监听器异常: " + e.toString());
                    }
                }
            }
            if (fireWill) publishWill(will);
        }
    }

    private void notifyOpened(MqttSession session) {
        for (MqttServerListener l : listeners) {
            try {
                l.onSessionOpened(session);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "onSessionOpened 监听器异常: " + e.toString());
            }
        }
    }
}
