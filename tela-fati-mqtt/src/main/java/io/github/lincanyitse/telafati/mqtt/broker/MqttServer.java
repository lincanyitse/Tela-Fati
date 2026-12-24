package io.github.lincanyitse.telafati.mqtt.broker;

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
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 纯 JDK 实现的 MQTT 3.1.1 内嵌 Broker（内存会话模型：{@code cleanSession=false} 持久会话跨 TCP 断连保留订阅、在途 QoS 1/2
 * 与有界离线消息队列，重连时回 {@code sessionPresent=true} 并按原 packetId 重发未确认报文；Broker 进程重启后不保留状态）。 网络读写基于虚拟线程与阻塞
 * Socket，零第三方依赖；同 clientId 重连自动接管旧连接，支持 QoS 0/1/2 确认、在途消息指数退避重传、KeepAlive 超时（1.5 倍）、遗嘱与可插拔认证/订阅仓储。
 */
public final class MqttServer implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(MqttServer.class.getName());
    private static final long KEEP_ALIVE_TIMEOUT_MS_PER_SECOND = 1500L;

    private final MqttBrokerConfig config;
    private final ClientRepository clientRepository;
    private final SubscribeRepository subscribeRepository;
    private final List<MqttServerListener> listeners = new CopyOnWriteArrayList<>();
    private final ConcurrentMap<String, BrokerSession> sessions = new ConcurrentHashMap<>();
    private final Set<ClientConnection> liveConnections = ConcurrentHashMap.newKeySet();

    private volatile boolean running;
    private ServerSocket serverSocket;
    private ExecutorService executor;
    private Thread acceptThread;
    private ScheduledExecutorService retryScheduler;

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

    /** 启动 TCP 监听与在途消息重试调度（幂等）。 */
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
        long tick =
                Math.max(
                        20L,
                        Math.min(
                                1000L,
                                Math.min(
                                        config.retryIntervalMillis(),
                                        config.sessionExpiryMillis() > 0
                                                ? config.sessionExpiryMillis()
                                                : 1000L)));
        retryScheduler =
                Executors.newSingleThreadScheduledExecutor(
                        Thread.ofPlatform().name("tela-mqtt-retry").daemon(true).factory());
        retryScheduler.scheduleWithFixedDelay(this::retryTick, tick, tick, TimeUnit.MILLISECONDS);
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
     * @return 当前在线（连接存活）的会话数（不含离线的持久会话）
     */
    public int sessionCount() {
        int n = 0;
        for (BrokerSession s : sessions.values()) {
            if (s.isOnline()) n++;
        }
        return n;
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
        for (BrokerSession s : sessions.values()) {
            s.discard();
            subscribeRepository.clearClient(s.clientId());
        }
        sessions.clear();
        ScheduledExecutorService rs = retryScheduler;
        if (rs != null) rs.shutdownNow();
        retryScheduler = null;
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
            BrokerSession target = sessions.get(m.clientId());
            if (target != null && !target.isReplaced()) {
                // MQTT-3.3.1-9：因既有订阅匹配而转发时 RETAIN 标志置 0
                target.deliver(topic, payload, m.qos(), false);
            }
        }
    }

    private void publishWill(MqttPacket.Will will) {
        if (will != null) {
            routePublish(will.topic(), will.payload(), will.qos(), will.retain());
        }
    }

    private void retryTick() {
        try {
            long now = System.currentTimeMillis();
            long expiry = config.sessionExpiryMillis();
            for (BrokerSession s : sessions.values()) {
                if (expiry > 0) {
                    // 过期判定与摘除必须在同一 bin 锁内完成，避免与并发 adoptSession 挂载新连接竞态误删在线会话
                    AtomicBoolean expired = new AtomicBoolean(false);
                    sessions.computeIfPresent(
                            s.clientId(),
                            (k, cur) -> {
                                if (cur == s && cur.isOfflineExpired(now, expiry)) {
                                    cur.discard();
                                    expired.set(true);
                                    return null;
                                }
                                return cur;
                            });
                    if (expired.get()) {
                        subscribeRepository.clearClient(s.clientId());
                        LOG.log(System.Logger.Level.INFO, "MQTT 持久会话空闲过期，已清理: " + s.clientId());
                    }
                    continue;
                }
                BrokerConnection conn = s.readyConnection();
                if (conn == null) continue;
                List<MqttPacket> retries = s.collectRetryPackets(now);
                for (MqttPacket pkt : retries) {
                    if (!conn.tryWrite(pkt)) break;
                }
            }
        } catch (Throwable t) {
            LOG.log(System.Logger.Level.WARNING, "MQTT 重试扫描异常: " + t);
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

    private final class ClientConnection implements MqttSession.Transport, BrokerConnection {
        private final Socket socket;
        private final ReentrantLock writeLock = new ReentrantLock();
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicBoolean gracefulDisconnect = new AtomicBoolean(false);

        private volatile String clientId;
        private volatile MqttPacket.Will will;
        private volatile MqttSession sessionHandle;
        private volatile BrokerSession session;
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

            String rawCid = connect.clientId();
            String cid;
            if (rawCid.isEmpty()) {
                if (!connect.cleanSession()) {
                    writePacket(new MqttPacket.ConnAck(false, 2));
                    return;
                }
                cid = "srv_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            } else {
                cid = rawCid;
            }
            final String fcid = cid;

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

            // 原子接管同 clientId 旧会话：持久会话（cleanSession=false）复用状态并返回 sessionPresent=true；
            // 其余情况新建会话并取代旧会话（旧连接被踢下线，其延迟清理不会误删新会话）。
            final ClientConnection self = this;
            final boolean cleanSession = connect.cleanSession();
            SessionAdoption adoption = adoptSession(fcid, cleanSession, self);
            BrokerSession target = adoption.target();
            boolean sessionPresent = adoption.sessionPresent();
            if (adoption.previousConnection() != null) {
                adoption.previousConnection().closeSuperseded();
            }
            if (adoption.replacedSession() != null) adoption.replacedSession().discard();
            if (!sessionPresent) {
                // 新会话（cleanSession=true 或顶替临时会话）一律不继承旧会话订阅；只有 sessionPresent=true 才保留
                subscribeRepository.clearClient(fcid);
            }
            this.clientId = fcid;
            this.will = connect.will();
            this.session = target;
            int keepAlive = connect.keepAlive();
            socket.setSoTimeout(
                    keepAlive > 0
                            ? (int)
                                    Math.min(
                                            Integer.MAX_VALUE,
                                            keepAlive * KEEP_ALIVE_TIMEOUT_MS_PER_SECOND)
                            : 0);
            writePacket(new MqttPacket.ConnAck(sessionPresent, 0));

            // 先 CONNACK 再恢复重发：会话锁内完成全部重发写出后才置 ready，期间并发投递入队保证顺序
            if (!target.writeResumeAndMarkReady(System.currentTimeMillis())) {
                return;
            }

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
                if (!target.isCurrent(this)) break;
                if (!dispatch(packet)) break;
            }
        }

        /** 新连接接管会话的结果：仅做内存状态变更，socket 关闭与订阅清理在 compute 外执行。 */
        private record SessionAdoption(
                BrokerSession target,
                boolean sessionPresent,
                BrokerConnection previousConnection,
                BrokerSession replacedSession) {}

        private SessionAdoption adoptSession(
                String cid, boolean cleanSession, ClientConnection self) {
            AtomicReference<SessionAdoption> result = new AtomicReference<>();
            sessions.compute(
                    cid,
                    (k, old) -> {
                        if (old != null && !cleanSession && old.isPersistent()) {
                            result.set(new SessionAdoption(old, true, old.attach(self), null));
                            return old;
                        }
                        BrokerConnection prev = null;
                        BrokerSession replaced = null;
                        if (old != null) {
                            prev = old.markReplacedAndDetach();
                            replaced = old;
                        }
                        BrokerSession fresh = new BrokerSession(cid, !cleanSession, config);
                        fresh.attach(self);
                        result.set(new SessionAdoption(fresh, false, prev, replaced));
                        return fresh;
                    });
            return result.get();
        }

        private boolean dispatch(MqttPacket packet) throws IOException {
            if (!running || closed.get()) return false;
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
                    if (session.storeInboundQos2(this, pub)) {
                        writePacket(MqttPacket.Ack.pubRec(pub.packetId()));
                    }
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
            BrokerSession.AckResult result = session.onAck(this, ack);
            if (result.toSend() != null) writePacket(result.toSend());
            if (result.deliverInbound() != null) deliverInbound(result.deliverInbound());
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
        public boolean tryWrite(MqttPacket packet) {
            try {
                writePacket(packet);
                return true;
            } catch (IOException | RuntimeException e) {
                closeSocketOnly();
                return false;
            }
        }

        @Override
        public boolean isClosed() {
            return closed.get() || socket.isClosed();
        }

        @Override
        public void closeConnection() {
            closeSocketOnly();
        }

        @Override
        public void closeSuperseded() {
            superseded = true;
            closeSocketOnly();
        }

        @Override
        public boolean publishToClient(String topic, byte[] payload, int qos, boolean retain) {
            if (closed.get() || !MqttTopics.isValidPublishTopic(topic) || qos < 0 || qos > 2) {
                return false;
            }
            BrokerSession s = session;
            return s != null && s.deliver(topic, payload, qos, retain);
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

            boolean fireWill =
                    !gracefulDisconnect.get()
                            && !superseded
                            && running
                            && clientId != null
                            && will != null;

            BrokerSession s = session;
            if (clientId != null && s != null && s.detach(this)) {
                if (!s.isPersistent()) {
                    if (sessions.remove(clientId, s)) {
                        subscribeRepository.clearClient(clientId);
                    }
                    s.discard();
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
