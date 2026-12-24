package io.github.lincanyitse.telafati.mqtt.client;

import io.github.lincanyitse.telafati.mqtt.ConfirmStatus;
import io.github.lincanyitse.telafati.mqtt.MqttTopics;
import io.github.lincanyitse.telafati.mqtt.codec.MqttPacket;
import io.github.lincanyitse.telafati.mqtt.codec.MqttPacketCodec;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import javax.net.ssl.SSLSocket;

/**
 * 纯 JDK 实现的 MQTT 3.1.1 客户端。 支持 QoS 0/1/2 发布与订阅、KeepAlive 心跳、可选 TLS 与可选指数退避自动重连； 所有写操作经单写锁串行化。
 * {@code cleanSession=false} 时支持持久会话：重连若 Broker 回 {@code sessionPresent=true} 则跳过重复订阅并按原 packetId
 * 重发未确认 PUBLISH（{@code DUP=1}）/PUBREL，否则重新订阅并丢弃旧在途。
 */
public final class MqttClient implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(MqttClient.class.getName());
    private static final long KEEP_ALIVE_TIMEOUT_MS_PER_SECOND = 1500L;

    /** 客户端出站在途状态：QoS 1 等 PUBACK；QoS 2 等 PUBREC 后转 PUBREL 等 PUBCOMP。 */
    private static final class ClientOutbound {
        final MqttPacket.Publish publish;
        final int qos;
        final boolean retain;
        ConfirmStatus stage;

        ClientOutbound(MqttPacket.Publish publish, int qos, boolean retain, ConfirmStatus stage) {
            this.publish = publish;
            this.qos = qos;
            this.retain = retain;
            this.stage = stage;
        }

        MqttPacket.Publish publishPacket(int packetId, boolean dup) {
            return new MqttPacket.Publish(
                    publish.topic(), publish.payload(), qos, packetId, dup, retain);
        }
    }

    private final MqttClientOptions options;
    private final ReentrantLock writeLock = new ReentrantLock();
    private final Object lifecycleLock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicInteger packetIdSeq = new AtomicInteger(0);

    private final ConcurrentMap<Integer, CompletableFuture<List<Integer>>> subAckFutures =
            new ConcurrentHashMap<>();
    private final ConcurrentMap<Integer, CompletableFuture<Boolean>> ackFutures =
            new ConcurrentHashMap<>();
    private final ConcurrentMap<Integer, ClientOutbound> outboundInflight =
            new ConcurrentHashMap<>();
    private final ConcurrentMap<Integer, MqttPacket.Publish> inboundQos2 =
            new ConcurrentHashMap<>();
    private final Map<String, Integer> subscriptions = new ConcurrentHashMap<>();

    private volatile Socket socket;
    private volatile InputStream in;
    private volatile OutputStream out;
    private volatile boolean connected;
    private volatile boolean sessionPresent;
    private volatile long connectionGeneration;
    private volatile BiConsumer<String, byte[]> messageListener;
    private volatile ScheduledExecutorService scheduler;
    private volatile ScheduledFuture<?> heartbeatFuture;
    private volatile ScheduledFuture<?> reconnectFuture;
    private volatile long lastInboundMillis;
    private volatile long lastOutboundMillis;

    /**
     * 创建客户端实例（尚未连接，调用 {@link #connect()} 建立连接）。
     *
     * @param options 客户端配置
     */
    public MqttClient(MqttClientOptions options) {
        if (options == null) throw new IllegalArgumentException("options 不能为 null");
        this.options = options;
    }

    /**
     * @return 客户端配置
     */
    public MqttClientOptions options() {
        return options;
    }

    /**
     * @return 当前是否与 Broker 建立会话
     */
    public boolean isConnected() {
        return connected && !closed.get();
    }

    /**
     * @return 最近一次 CONNACK 是否表明 Broker 恢复了既有会话（{@code cleanSession=true} 时恒为 {@code false}）
     */
    public boolean sessionPresent() {
        return sessionPresent;
    }

    /**
     * 设置下行 PUBLISH 消息监听回调（收到订阅主题消息时触发；参数为 topic 与 payload 字节）。
     *
     * @param listener 回调（{@code null} 清除）
     */
    public void setMessageListener(BiConsumer<String, byte[]> listener) {
        this.messageListener = listener;
    }

    /**
     * 同步连接 Broker 并完成 CONNECT/CONNACK 握手：若 {@code cleanSession=false} 且 Broker 回 {@code
     * sessionPresent=true}，跳过重复订阅而重发未确认在途消息；否则按订阅表恢复订阅。
     *
     * @throws IOException 网络连接或握手读写失败
     * @throws IllegalStateException 被 Broker 拒绝或连接超时/已关闭
     */
    public void connect() throws IOException {
        boolean resumed;
        synchronized (lifecycleLock) {
            if (closed.get()) throw new IllegalStateException("MqttClient 已关闭，不能重新连接");
            if (isConnected()) return;
            connected = false;
            cancelHeartbeat();
            closeSocketOnly();
            connectionGeneration++;
            final long myGen = connectionGeneration;

            Socket s = createSocket();
            try {
                s.setTcpNoDelay(true);
                s.setKeepAlive(true);
                s.connect(
                        new InetSocketAddress(options.host(), options.port()),
                        options.connectTimeoutMillis());
                if (s instanceof SSLSocket ssl) {
                    ssl.setSoTimeout(options.connectTimeoutMillis());
                    ssl.startHandshake();
                }
                InputStream sin = new BufferedInputStream(s.getInputStream(), 8192);
                OutputStream sout = s.getOutputStream();

                MqttPacket.Connect connectPkt =
                        new MqttPacket.Connect(
                                options.clientId(),
                                options.username(),
                                options.password() == null
                                        ? null
                                        : options.password().getBytes(StandardCharsets.UTF_8),
                                options.cleanSession(),
                                options.keepAliveSeconds(),
                                options.will());
                writeLock.lock();
                try {
                    sout.write(MqttPacketCodec.encode(connectPkt));
                    sout.flush();
                } finally {
                    writeLock.unlock();
                }

                s.setSoTimeout(options.connectTimeoutMillis());
                MqttPacket ack =
                        MqttPacketCodec.decode(sin, MqttPacketCodec.DEFAULT_MAX_PACKET_SIZE);
                if (!(ack instanceof MqttPacket.ConnAck connAck)) {
                    throw new IllegalStateException(
                            "MQTT 握手未收到 CONNACK，收到: "
                                    + (ack == null ? "EOF" : ack.getClass().getSimpleName()));
                }
                if (connAck.returnCode() != 0) {
                    throw new IllegalStateException(
                            "MQTT 连接被 Broker 拒绝，返回码 "
                                    + connAck.returnCode()
                                    + ": "
                                    + describeReturnCode(connAck.returnCode()));
                }

                resumed = !options.cleanSession() && connAck.sessionPresent();
                this.sessionPresent = resumed;
                this.socket = s;
                this.in = sin;
                this.out = sout;
                s.setSoTimeout(readTimeoutFor(options.keepAliveSeconds()));
                this.lastInboundMillis = System.currentTimeMillis();
                this.lastOutboundMillis = System.currentTimeMillis();
                this.connected = true;
                Thread.ofVirtual()
                        .name("tela-mqtt-client-rx")
                        .start(() -> readerLoop(s, sin, myGen));
                startHeartbeat();
            } catch (IOException | RuntimeException e) {
                closeQuietly(s);
                throw e;
            }
        }

        // 在 lifecycleLock 外执行恢复流程，避免阻塞占用生命周期锁
        if (resumed) {
            // Broker 保留会话：跳过重复 SUBSCRIBE，按原 packetId 重发在途 PUBLISH(dup=1)/PUBREL
            resendOutboundInflight();
        } else {
            // Broker 未保留会话：立即失败上次断连时为自动重连保留的 ackFutures，避免调用方干等超时，再丢弃旧状态并重订阅
            failInflightAcks(new IllegalStateException("MQTT Broker 未恢复持久会话，旧在途消息已丢弃"));
            discardSessionState();
            for (Map.Entry<String, Integer> e : subscriptions.entrySet()) {
                try {
                    subscribeInternal(
                            List.of(new MqttPacket.TopicFilter(e.getKey(), e.getValue())), false);
                } catch (RuntimeException ex) {
                    LOG.log(
                            System.Logger.Level.WARNING,
                            "重连后恢复订阅失败 topic=" + e.getKey() + ": " + ex.getMessage());
                }
            }
        }
    }

    private void discardSessionState() {
        outboundInflight.clear();
        inboundQos2.clear();
    }

    private void failInflightAcks(Throwable error) {
        for (Integer pid : List.copyOf(outboundInflight.keySet())) {
            CompletableFuture<Boolean> f = ackFutures.remove(pid);
            if (f != null) f.completeExceptionally(error);
        }
    }

    private void resendOutboundInflight() {
        for (Map.Entry<Integer, ClientOutbound> e : outboundInflight.entrySet()) {
            int pid = e.getKey();
            ClientOutbound out = e.getValue();
            try {
                if (out.stage == ConfirmStatus.PUBREL) {
                    sendPacket(MqttPacket.Ack.pubRel(pid));
                } else {
                    sendPacket(out.publishPacket(pid, true));
                }
            } catch (RuntimeException ex) {
                LOG.log(
                        System.Logger.Level.WARNING,
                        "重连后重发在途消息失败 packetId=" + pid + ": " + ex.getMessage());
                break;
            }
        }
    }

    /**
     * 订阅单个主题过滤器并同步等待 SUBACK。
     *
     * @param topicFilter 主题过滤器（可含通配符）
     * @param qos 请求 QoS（0~2）
     * @return Broker 授予的 QoS（或 0x80 表示失败）
     */
    public int subscribe(String topicFilter, int qos) {
        List<Integer> codes = subscribe(List.of(new MqttPacket.TopicFilter(topicFilter, qos)));
        return codes.get(0);
    }

    /**
     * 批量订阅并同步等待 SUBACK。
     *
     * @param filters 订阅项列表
     * @return 与请求等长等序的返回码
     */
    public List<Integer> subscribe(List<MqttPacket.TopicFilter> filters) {
        return subscribeInternal(filters, true);
    }

    private List<Integer> subscribeInternal(
            List<MqttPacket.TopicFilter> filters, boolean remember) {
        requireConnected();
        int pid = nextPacketId();
        CompletableFuture<List<Integer>> future = new CompletableFuture<>();
        subAckFutures.put(pid, future);
        try {
            sendPacket(new MqttPacket.Subscribe(pid, filters));
            List<Integer> codes = future.get(options.connectTimeoutMillis(), TimeUnit.MILLISECONDS);
            if (remember) {
                for (int i = 0; i < filters.size(); i++) {
                    Integer granted =
                            i < codes.size() ? codes.get(i) : MqttPacketCodec.SUBACK_FAILURE;
                    if (granted != null && granted != MqttPacketCodec.SUBACK_FAILURE) {
                        subscriptions.put(filters.get(i).filter(), granted);
                    }
                }
            }
            return codes;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("MQTT SUBSCRIBE 等待被中断", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException(
                    "MQTT SUBSCRIBE 失败: " + rootMessage(e.getCause()), e.getCause());
        } catch (TimeoutException e) {
            throw new IllegalStateException("MQTT SUBSCRIBE 等待 SUBACK 超时", e);
        } finally {
            subAckFutures.remove(pid);
        }
    }

    /**
     * 批量取消订阅并同步等待 UNSUBACK。
     *
     * @param topics 主题过滤器列表
     */
    public void unsubscribe(String... topics) {
        if (topics == null || topics.length == 0) return;
        requireConnected();
        List<String> list = List.of(topics);
        int pid = nextPacketId();
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        ackFutures.put(pid, future);
        try {
            sendPacket(new MqttPacket.Unsubscribe(pid, list));
            future.get(options.connectTimeoutMillis(), TimeUnit.MILLISECONDS);
            for (String t : list) subscriptions.remove(t);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("MQTT UNSUBSCRIBE 等待被中断", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException(
                    "MQTT UNSUBSCRIBE 失败: " + rootMessage(e.getCause()), e.getCause());
        } catch (TimeoutException e) {
            throw new IllegalStateException("MQTT UNSUBSCRIBE 等待 UNSUBACK 超时", e);
        } finally {
            ackFutures.remove(pid);
        }
    }

    /**
     * 发布消息（QoS 0 立即发出返回；QoS 1/2 同步等待对应确认完成）。
     *
     * @param topic 主题名
     * @param payload 载荷字节
     * @param qos QoS（0~2）
     * @param retain 保留标志
     */
    public void publish(String topic, byte[] payload, int qos, boolean retain) {
        if (!MqttTopics.isValidPublishTopic(topic)) {
            throw new IllegalArgumentException("非法发布 topic: " + topic);
        }
        if (qos < 0 || qos > 2) throw new IllegalArgumentException("非法 QoS: " + qos);
        requireConnected();
        byte[] data = payload == null ? new byte[0] : payload;
        if (qos == 0) {
            sendPacket(new MqttPacket.Publish(topic, data, 0, 0, false, retain));
            return;
        }
        int pid = nextPacketId();
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        ackFutures.put(pid, future);
        MqttPacket.Publish pkt = new MqttPacket.Publish(topic, data, qos, pid, false, retain);
        outboundInflight.put(
                pid,
                new ClientOutbound(
                        pkt, qos, retain, qos == 1 ? ConfirmStatus.PUBLISH : ConfirmStatus.PUBREC));
        try {
            sendPacket(pkt);
            future.get(options.connectTimeoutMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            removeInflightIfAbandoned(pid);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("MQTT PUBLISH 等待确认被中断", e);
        } catch (ExecutionException e) {
            outboundInflight.remove(pid);
            throw new IllegalStateException(
                    "MQTT PUBLISH 失败: " + rootMessage(e.getCause()), e.getCause());
        } catch (TimeoutException e) {
            outboundInflight.remove(pid);
            throw new IllegalStateException("MQTT PUBLISH 等待确认超时（qos=" + qos + "）", e);
        } catch (RuntimeException e) {
            outboundInflight.remove(pid);
            throw e;
        } finally {
            ackFutures.remove(pid);
        }
    }

    private void removeInflightIfAbandoned(int pid) {
        boolean retainedForReconnect =
                !options.cleanSession()
                        && options.autoReconnect()
                        && !closed.get()
                        && !isConnected();
        if (!retainedForReconnect) outboundInflight.remove(pid);
    }

    /** 主动发送 DISCONNECT 并断开 TCP（不会触发自动重连；之后仍可再次调用 {@link #connect()}）。 */
    public void disconnect() {
        synchronized (lifecycleLock) {
            if (connected && out != null) {
                try {
                    byte[] bytes = MqttPacketCodec.encode(new MqttPacket.Disconnect());
                    writeLock.lock();
                    try {
                        out.write(bytes);
                        out.flush();
                    } finally {
                        writeLock.unlock();
                    }
                } catch (IOException | RuntimeException ignored) {
                    // 主动断开阶段忽略写异常
                }
            }
            connected = false;
            connectionGeneration++;
            cancelHeartbeat();
            closeSocketOnly();
            failPending(new IllegalStateException("MQTT 客户端主动断开"));
            if (options.cleanSession()) {
                discardSessionState();
            }
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        disconnect();
        discardSessionState();
        ScheduledExecutorService sch = scheduler;
        if (sch != null) sch.shutdownNow();
    }

    private Socket createSocket() throws IOException {
        return options.sslSocketFactory() != null
                ? options.sslSocketFactory().createSocket()
                : new Socket();
    }

    private void readerLoop(Socket genSocket, InputStream genIn, long gen) {
        try {
            while (!closed.get() && connectionGeneration == gen) {
                MqttPacket packet =
                        MqttPacketCodec.decode(genIn, MqttPacketCodec.DEFAULT_MAX_PACKET_SIZE);
                if (packet == null) break;
                lastInboundMillis = System.currentTimeMillis();
                handleInbound(packet);
            }
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.DEBUG, "MQTT 客户端读循环退出: " + String.valueOf(e.getMessage()));
        } finally {
            onConnectionLost(gen);
        }
    }

    private void handleInbound(MqttPacket packet) throws IOException {
        if (packet instanceof MqttPacket.Publish p) {
            switch (p.qos()) {
                case 0 -> notifyMessage(p);
                case 1 -> {
                    sendPacket(MqttPacket.Ack.pubAck(p.packetId()));
                    notifyMessage(p);
                }
                case 2 -> {
                    inboundQos2.putIfAbsent(p.packetId(), p);
                    sendPacket(MqttPacket.Ack.pubRec(p.packetId()));
                }
                default -> LOG.log(System.Logger.Level.WARNING, "收到非法 QoS PUBLISH: " + p.qos());
            }
            return;
        }
        if (packet instanceof MqttPacket.Ack a) {
            int pid = a.packetId();
            switch (a.type()) {
                case PUBACK, PUBCOMP -> {
                    outboundInflight.remove(pid);
                    CompletableFuture<Boolean> f = ackFutures.remove(pid);
                    if (f != null) f.complete(Boolean.TRUE);
                }
                case PUBREC -> {
                    ClientOutbound out = outboundInflight.get(pid);
                    if (out != null) out.stage = ConfirmStatus.PUBREL;
                    sendPacket(MqttPacket.Ack.pubRel(pid));
                }
                case PUBREL -> {
                    MqttPacket.Publish stored = inboundQos2.remove(pid);
                    sendPacket(MqttPacket.Ack.pubComp(pid));
                    if (stored != null) notifyMessage(stored);
                }
                default -> LOG.log(System.Logger.Level.DEBUG, "忽略 ACK: " + a.type());
            }
            return;
        }
        if (packet instanceof MqttPacket.SubAck sa) {
            CompletableFuture<List<Integer>> f = subAckFutures.remove(sa.packetId());
            if (f != null) f.complete(sa.returnCodes());
        } else if (packet instanceof MqttPacket.UnsubAck ua) {
            CompletableFuture<Boolean> f = ackFutures.remove(ua.packetId());
            if (f != null) f.complete(Boolean.TRUE);
        }
    }

    private void notifyMessage(MqttPacket.Publish p) {
        BiConsumer<String, byte[]> l = messageListener;
        if (l != null) {
            try {
                l.accept(p.topic(), p.payload());
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "MQTT 消息监听回调异常: " + e.toString());
            }
        }
    }

    private void onConnectionLost(long gen) {
        boolean shouldReconnect;
        synchronized (lifecycleLock) {
            if (gen != connectionGeneration) return;
            connected = false;
            connectionGeneration++;
            cancelHeartbeat();
            closeSocketOnly();
            // 持久会话且将自动重连时保留 outboundInflight/inboundQos2 与等待中的 ackFutures，
            // 重连后按 sessionPresent 续发或丢弃；否则立即失败待确认请求并清空状态。
            boolean keepSessionState =
                    !options.cleanSession() && options.autoReconnect() && !closed.get();
            failPending(new IllegalStateException("MQTT 连接已断开"), keepSessionState);
            if (!keepSessionState) discardSessionState();
            shouldReconnect = options.autoReconnect() && !closed.get();
        }
        if (shouldReconnect) scheduleReconnect(1_000L);
    }

    private void scheduleReconnect(long delayMs) {
        if (closed.get() || !options.autoReconnect()) return;
        ScheduledExecutorService sch = ensureScheduler();
        ScheduledFuture<?> prev = reconnectFuture;
        if (prev != null) prev.cancel(false);
        reconnectFuture =
                sch.schedule(
                        () -> {
                            if (closed.get() || isConnected()) return;
                            try {
                                connect();
                            } catch (Exception e) {
                                LOG.log(
                                        System.Logger.Level.DEBUG,
                                        "MQTT 自动重连失败，稍后重试: " + e.getMessage());
                                long nextDelay = Math.min(30_000L, delayMs * 2L);
                                scheduleReconnect(nextDelay);
                            }
                        },
                        delayMs,
                        TimeUnit.MILLISECONDS);
    }

    private void startHeartbeat() {
        int keepAlive = options.keepAliveSeconds();
        if (keepAlive <= 0) return;
        ScheduledExecutorService sch = ensureScheduler();
        long periodSeconds = Math.max(1L, keepAlive / 2L);
        cancelHeartbeat();
        heartbeatFuture =
                sch.scheduleWithFixedDelay(
                        () -> {
                            if (!isConnected() || closed.get()) return;
                            try {
                                long now = System.currentTimeMillis();
                                if (now - lastInboundMillis
                                        > keepAlive * KEEP_ALIVE_TIMEOUT_MS_PER_SECOND) {
                                    LOG.log(System.Logger.Level.DEBUG, "MQTT 心跳超时，主动关闭连接");
                                    synchronized (lifecycleLock) {
                                        if (!closed.get()) onConnectionLost(connectionGeneration);
                                    }
                                    return;
                                }
                                if (now - lastOutboundMillis >= periodSeconds * 1000L) {
                                    sendPacket(new MqttPacket.PingReq());
                                }
                            } catch (RuntimeException e) {
                                LOG.log(
                                        System.Logger.Level.DEBUG,
                                        "MQTT 心跳检查异常: " + e.getMessage());
                            }
                        },
                        periodSeconds,
                        periodSeconds,
                        TimeUnit.SECONDS);
    }

    private ScheduledExecutorService ensureScheduler() {
        ScheduledExecutorService sch = scheduler;
        if (sch == null || sch.isShutdown()) {
            synchronized (lifecycleLock) {
                if (scheduler == null || scheduler.isShutdown()) {
                    scheduler =
                            Executors.newSingleThreadScheduledExecutor(
                                    Thread.ofPlatform()
                                            .name("tela-mqtt-client-timer")
                                            .daemon(true)
                                            .factory());
                }
                return scheduler;
            }
        }
        return sch;
    }

    private void cancelHeartbeat() {
        ScheduledFuture<?> f = heartbeatFuture;
        if (f != null) {
            f.cancel(false);
            heartbeatFuture = null;
        }
    }

    private void sendPacket(MqttPacket packet) {
        byte[] bytes = MqttPacketCodec.encode(packet);
        writeLock.lock();
        try {
            OutputStream target = out;
            if (!connected || target == null || closed.get()) {
                throw new IllegalStateException("MQTT 客户端未连接");
            }
            target.write(bytes);
            target.flush();
            lastOutboundMillis = System.currentTimeMillis();
        } catch (IOException e) {
            throw new IllegalStateException("MQTT 写入失败: " + e.getMessage(), e);
        } finally {
            writeLock.unlock();
        }
    }

    private void requireConnected() {
        if (!isConnected()) throw new IllegalStateException("MQTT 客户端尚未连接");
    }

    private int nextPacketId() {
        return packetIdSeq.updateAndGet(v -> v >= 0xFFFF ? 1 : v + 1);
    }

    private void closeSocketOnly() {
        Socket s = socket;
        if (s != null) closeQuietly(s);
    }

    private void failPending(Throwable error, boolean keepAckFutures) {
        for (CompletableFuture<?> f : subAckFutures.values()) f.completeExceptionally(error);
        subAckFutures.clear();
        if (!keepAckFutures) {
            for (CompletableFuture<?> f : ackFutures.values()) f.completeExceptionally(error);
            ackFutures.clear();
        }
    }

    private void failPending(Throwable error) {
        failPending(error, false);
    }

    private static int readTimeoutFor(int keepAliveSeconds) {
        return keepAliveSeconds > 0
                ? (int)
                        Math.min(
                                Integer.MAX_VALUE,
                                keepAliveSeconds * KEEP_ALIVE_TIMEOUT_MS_PER_SECOND)
                : 0;
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
                // 关闭异常忽略
            }
        }
    }

    private static String rootMessage(Throwable t) {
        return t == null ? "未知原因" : String.valueOf(t.getMessage());
    }

    private static String describeReturnCode(int code) {
        return switch (code) {
            case 1 -> "协议版本不支持（仅支持 MQTT 3.1.1）";
            case 2 -> "客户端标识符被拒";
            case 3 -> "Broker 不可用";
            case 4 -> "用户名或密码错误";
            case 5 -> "未授权连接";
            default -> "未知拒绝码";
        };
    }
}
