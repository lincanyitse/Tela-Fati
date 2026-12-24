package io.github.lincanyitse.telafati.starter.xiaozhi;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.mqtt.broker.MqttAuthResult;
import io.github.lincanyitse.telafati.mqtt.broker.MqttAuthenticator;
import io.github.lincanyitse.telafati.mqtt.broker.MqttBrokerConfig;
import io.github.lincanyitse.telafati.mqtt.broker.MqttServer;
import io.github.lincanyitse.telafati.mqtt.broker.MqttServerListener;
import io.github.lincanyitse.telafati.mqtt.broker.MqttSession;
import io.github.lincanyitse.telafati.mqtt.codec.MqttPacket;
import io.github.lincanyitse.telafati.starter.EmotionResolver;
import io.github.lincanyitse.telafati.starter.EngineSessionGuard;
import io.github.lincanyitse.telafati.starter.TelaFatiProperties;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * xiaozhi MQTT + UDP 传输桥（内嵌 {@code tela-fati-mqtt} 3.1.1 Broker + AES-128-CTR UDP 音频通道）。
 *
 * <p>控制信令走 MQTT：设备发 {@code transport:"udp"} 的 hello 后，服务端经该 MQTT 连接直接向设备回复 PUBLISH（topic 为 {@code
 * reply-topic}，默认 {@code devices/p2p/<mac下划线>}）下发 key/nonce/port，后续 JSON 控制仍直发该 MQTT 会话 socket，Opus
 * 音频经 UDP 加解密； 语音对话状态机复用 {@link XiaozhiSession}，与 {@code /xiaozhi/v1/} 共享 {@code
 * EngineSessionGuard} 并发上限。
 */
public final class XiaozhiMqttGateway implements SmartLifecycle, AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(XiaozhiMqttGateway.class);

    private final StreamingVadEngine vad;
    private final AsrEngine asr;
    private final StreamingLlmEngine llm;
    private final StreamingTtsEngine tts;
    private final TelaFatiProperties properties;
    private final TelaFatiProperties.Mqtt mqttProps;
    private final EngineSessionGuard guard;
    private final EmotionResolver emotionResolver;
    private final MqttAuthenticator authenticator;

    private final ConcurrentMap<MqttSession, DeviceBridge> bridgesBySession =
            new ConcurrentHashMap<>();
    private final ConcurrentMap<Integer, UdpChannel> channelsBySsrc = new ConcurrentHashMap<>();

    private volatile MqttServer mqttServer;
    private volatile DatagramSocket udpSocket;
    private volatile Thread udpThread;
    private volatile Thread idleThread;
    private volatile boolean running;

    private static final long SESSION_IDLE_MILLIS = 300_000L;

    public XiaozhiMqttGateway(
            StreamingVadEngine vad,
            AsrEngine asr,
            StreamingLlmEngine llm,
            StreamingTtsEngine tts,
            TelaFatiProperties properties,
            EngineSessionGuard guard,
            EmotionResolver emotionResolver,
            MqttAuthenticator customAuthenticator) {
        this.vad = vad;
        this.asr = asr;
        this.llm = llm;
        this.tts = tts;
        this.properties = properties;
        this.mqttProps = properties.getXiaozhi().getMqtt();
        this.guard = guard;
        this.emotionResolver = emotionResolver;
        this.authenticator =
                customAuthenticator != null ? customAuthenticator : buildDefaultAuthenticator();
    }

    @Override
    public synchronized void start() {
        if (running) return;
        MqttBrokerConfig brokerCfg =
                MqttBrokerConfig.defaults()
                        .withPort(mqttProps.getPort())
                        .withBindAddress(mqttProps.getBindAddress())
                        .withAuthenticator(authenticator);
        MqttServer server = new MqttServer(brokerCfg);
        server.addListener(serverListener);
        DatagramSocket udp = null;
        try {
            server.start();
            udp =
                    new DatagramSocket(
                            new InetSocketAddress(
                                    mqttProps.getBindAddress(), mqttProps.getUdpPort()));
            this.mqttServer = server;
            this.udpSocket = udp;
            this.running = true;
            this.udpThread =
                    Thread.ofVirtual().name("tela-xiaozhi-udp-recv").start(this::udpReceiveLoop);
            this.idleThread =
                    Thread.ofVirtual().name("tela-xiaozhi-mqtt-idle").start(this::idleReclaimLoop);
            warnIfAnonymousNonLoopback();
            LOGGER.info(
                    "xiaozhi MQTT+UDP 网关已启动: MQTT {}:{}, UDP {}:{}, publicHost={}",
                    mqttProps.getBindAddress(),
                    server.port(),
                    mqttProps.getBindAddress(),
                    udp.getLocalPort(),
                    mqttProps.getPublicHost());
        } catch (Exception e) {
            server.close();
            closeQuietly(udp);
            this.mqttServer = null;
            this.udpSocket = null;
            this.running = false;
            throw new IllegalStateException(
                    "xiaozhi MQTT+UDP 网关启动失败（请检查端口占用）: " + e.getMessage(), e);
        }
    }

    @Override
    public void stop() {
        Thread threadToInterrupt;
        synchronized (this) {
            if (!running && mqttServer == null && udpSocket == null) return;
            running = false;
            for (DeviceBridge b : List.copyOf(bridgesBySession.values())) {
                b.closeActiveChannel();
            }
            bridgesBySession.clear();
            channelsBySsrc.clear();

            DatagramSocket udp = udpSocket;
            udpSocket = null;
            closeQuietly(udp);

            MqttServer server = mqttServer;
            mqttServer = null;
            if (server != null) server.close();

            threadToInterrupt = udpThread;
            udpThread = null;
            Thread idle = idleThread;
            idleThread = null;
            if (idle != null) idle.interrupt();
        }
        if (threadToInterrupt != null) threadToInterrupt.interrupt();
        LOGGER.info("xiaozhi MQTT+UDP 网关已停止");
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public void close() {
        stop();
    }

    /**
     * @return 实际监听的 MQTT TCP 端口（未启动返回 -1）
     */
    public int mqttPort() {
        MqttServer s = mqttServer;
        return s == null ? -1 : s.port();
    }

    /**
     * @return 实际监听的 UDP 端口（未启动返回 -1）
     */
    public int udpPort() {
        DatagramSocket s = udpSocket;
        return s == null ? -1 : s.getLocalPort();
    }

    private void udpReceiveLoop() {
        DatagramSocket udp = udpSocket;
        if (udp == null) return;
        byte[] buffer = new byte[65536];
        while (running && !udp.isClosed()) {
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                udp.receive(packet);
            } catch (SocketException e) {
                if (!running || udp.isClosed()) return;
                LOGGER.debug("xiaozhi UDP receive SocketException: {}", e.getMessage());
                continue;
            } catch (IOException e) {
                if (!running || udp.isClosed()) return;
                LOGGER.warn("xiaozhi UDP receive IO 异常: {}", e.getMessage());
                continue;
            }
            handleUdpDatagram(packet.getData(), packet.getLength(), packet.getSocketAddress());
        }
    }

    private void handleUdpDatagram(byte[] data, int length, SocketAddress from) {
        XiaozhiUdpCodec.Header hdr = XiaozhiUdpCodec.parseHeader(data, length);
        if (hdr == null) return;
        UdpChannel ch = channelsBySsrc.get(hdr.ssrc());
        if (ch == null || !ch.active || ch.session == null) return;

        long seqUnsigned = Integer.toUnsignedLong(hdr.sequence());
        if (ch.lastRemoteSequence >= 0 && seqUnsigned <= ch.lastRemoteSequence) {
            LOGGER.debug(
                    "丢弃重复/过期 UDP 音频序列号 ssrc={} seq={} last={}",
                    hdr.ssrc(),
                    seqUnsigned,
                    ch.lastRemoteSequence);
            return;
        }
        final byte[] opus;
        try {
            opus = XiaozhiUdpCodec.decrypt(ch.key, data, length);
        } catch (Throwable t) {
            LOGGER.debug("UDP 音频解密失败丢弃 ssrc={}: {}", hdr.ssrc(), t.getMessage());
            return;
        }
        try {
            ch.session.onAudioPacket(opus);
        } catch (Throwable t) {
            LOGGER.warn("UDP 音频处理异常（会话保持存活）ssrc={}: {}", hdr.ssrc(), t.toString());
            return;
        }
        // 仅解密与投递均成功的包才推进去重水位，避免伪造/损坏包抬高水位导致后续合法包全被丢弃
        ch.lastRemoteSequence = seqUnsigned;
        ch.lastActivityMillis = System.currentTimeMillis();
        if (from instanceof InetSocketAddress isa) {
            ch.remoteAddress = isa;
        }
    }

    private void idleReclaimLoop() {
        while (running) {
            try {
                Thread.sleep(30_000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            long now = System.currentTimeMillis();
            for (UdpChannel ch : List.copyOf(channelsBySsrc.values())) {
                if (ch.active && now - ch.lastActivityMillis > SESSION_IDLE_MILLIS) {
                    LOGGER.info("xiaozhi MQTT+UDP 会话空闲超时，释放 ssrc={}", ch.ssrc);
                    DeviceBridge owner = null;
                    for (DeviceBridge b : bridgesBySession.values()) {
                        if (b.activeChannel == ch) {
                            owner = b;
                            break;
                        }
                    }
                    if (owner != null) owner.closeActiveChannel();
                }
            }
        }
    }

    private void warnIfAnonymousNonLoopback() {
        boolean anonymous =
                (mqttProps.getUsername() == null || mqttProps.getUsername().isEmpty())
                        && (mqttProps.getPassword() == null || mqttProps.getPassword().isEmpty());
        if (!anonymous) return;
        String bind = mqttProps.getBindAddress();
        boolean loopback =
                bind == null
                        || bind.isBlank()
                        || "127.0.0.1".equals(bind)
                        || "::1".equals(bind)
                        || "localhost".equalsIgnoreCase(bind);
        if (!loopback) {
            LOGGER.warn(
                    "xiaozhi MQTT 以匿名方式监听非回环地址 {}，仅建议本机调试；生产请配置 username/password 或自定义 MqttAuthenticator",
                    bind);
        }
    }

    private void sendUdpAudio(UdpChannel ch, byte[] opusPacket, int timestampMs) {
        DatagramSocket udp = udpSocket;
        InetSocketAddress target = ch.remoteAddress;
        if (!running || !ch.active || udp == null || udp.isClosed() || target == null) {
            // 尚未学到设备 UDP 回程地址时按官方网关行为静默跳过（待首个上行包到达后即可下发）
            return;
        }
        byte[] packet =
                XiaozhiUdpCodec.encryptPacket(
                        ch.key,
                        opusPacket,
                        ch.ssrc,
                        timestampMs,
                        ch.localSequence.incrementAndGet());
        try {
            udp.send(new DatagramPacket(packet, packet.length, target));
        } catch (IOException e) {
            if (running) LOGGER.debug("xiaozhi UDP 下行发送失败: {}", e.getMessage());
        }
    }

    private final MqttServerListener serverListener =
            new MqttServerListener() {
                @Override
                public void onPublish(MqttSession session, MqttPacket.Publish publish) {
                    DeviceBridge bridge =
                            bridgesBySession.computeIfAbsent(session, DeviceBridge::new);
                    bridge.onMqttJson(new String(publish.payload(), StandardCharsets.UTF_8));
                }

                @Override
                public void onSessionClosed(MqttSession session) {
                    DeviceBridge bridge = bridgesBySession.remove(session);
                    if (bridge != null) bridge.closeActiveChannel();
                }
            };

    private String buildServerHello(String sessionId, UdpChannel ch, String serverHost) {
        TelaFatiProperties.Codec cc = properties.getCodec();
        Map<String, Object> hello = new LinkedHashMap<>();
        hello.put("type", "hello");
        hello.put("version", 3);
        hello.put("transport", "udp");
        hello.put("session_id", sessionId);

        Map<String, Object> udp = new LinkedHashMap<>();
        udp.put("server", serverHost);
        udp.put("port", udpPort());
        udp.put("encryption", XiaozhiUdpCodec.ENCRYPTION_AES_128_CTR);
        udp.put("key", XiaozhiUdpCodec.toHex(ch.key));
        udp.put("nonce", XiaozhiUdpCodec.toHex(ch.nonce));
        hello.put("udp", udp);

        Map<String, Object> audio = new LinkedHashMap<>();
        audio.put("format", "opus");
        audio.put("sample_rate", cc.getDownlinkSampleRate());
        audio.put("channels", 1);
        audio.put("frame_duration", cc.getDownlinkFrameDurationMs());
        hello.put("audio_params", audio);
        return Json.stringify(hello);
    }

    private String resolvePublicHost(MqttSession session) {
        String configured = mqttProps.getPublicHost();
        if (configured != null && !configured.isBlank()) return configured.strip();
        InetSocketAddress local = session.localAddress();
        if (local != null
                && local.getAddress() != null
                && !local.getAddress().isAnyLocalAddress()) {
            return local.getAddress().getHostAddress();
        }
        try {
            InetAddress host = InetAddress.getLocalHost();
            if (host != null && !host.isAnyLocalAddress()) return host.getHostAddress();
        } catch (IOException ignored) {
            // 回退 127.0.0.1
        }
        return "127.0.0.1";
    }

    private String resolveReplyTopic(String clientId) {
        String rawClient = clientId == null ? "" : clientId;
        String macSegment = rawClient;
        int idx = rawClient.indexOf("@@@");
        if (idx >= 0) {
            int start = idx + 3;
            int next = rawClient.indexOf("@@@", start);
            macSegment = next >= 0 ? rawClient.substring(start, next) : rawClient.substring(start);
        }
        String macUnderscore = macSegment.replace(':', '_');
        String template = mqttProps.getReplyTopic();
        if (template == null || template.isBlank()) {
            return "devices/p2p/" + macUnderscore;
        }
        return template.replace("{clientId}", rawClient).replace("{mac}", macUnderscore);
    }

    private MqttAuthenticator buildDefaultAuthenticator() {
        String user = mqttProps.getUsername();
        String pass = mqttProps.getPassword();
        boolean hasUser = user != null && !user.isEmpty();
        boolean hasPass = pass != null && !pass.isEmpty();
        if (!hasUser && !hasPass) {
            return MqttAuthenticator.allowAll();
        }
        byte[] expectedUser = hasUser ? user.getBytes(StandardCharsets.UTF_8) : null;
        byte[] expectedPass = hasPass ? pass.getBytes(StandardCharsets.UTF_8) : null;
        return ctx -> {
            boolean uOk =
                    expectedUser == null
                            || secureEquals(
                                    expectedUser,
                                    ctx.username() != null
                                            ? ctx.username().getBytes(StandardCharsets.UTF_8)
                                            : null);
            boolean pOk = expectedPass == null || secureEquals(expectedPass, ctx.password());
            return uOk && pOk ? MqttAuthResult.allow() : MqttAuthResult.reject(4, "MQTT 用户名或密码不匹配");
        };
    }

    private static boolean secureEquals(byte[] expected, byte[] actual) {
        if (expected == null || actual == null) return false;
        return MessageDigest.isEqual(expected, actual);
    }

    private static void closeQuietly(AutoCloseable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Exception ignored) {
                // 清理异常忽略
            }
        }
    }

    private final class UdpChannel {
        final int ssrc;
        final byte[] key;
        final byte[] nonce;
        final AtomicInteger localSequence = new AtomicInteger(0);
        volatile long lastRemoteSequence = -1L;
        volatile InetSocketAddress remoteAddress;
        volatile XiaozhiSession session;
        volatile boolean active = true;
        volatile long lastActivityMillis = System.currentTimeMillis();
        final AtomicBoolean guardReleased = new AtomicBoolean(false);

        UdpChannel(int ssrc, byte[] key, byte[] nonce) {
            this.ssrc = ssrc;
            this.key = key;
            this.nonce = nonce;
        }

        void releaseGuardOnce() {
            if (guardReleased.compareAndSet(false, true)) guard.release();
        }
    }

    private final class DeviceBridge {
        final MqttSession mqttSession;
        final String replyTopic;
        volatile UdpChannel activeChannel;

        DeviceBridge(MqttSession session) {
            this.mqttSession = session;
            this.replyTopic = resolveReplyTopic(session.clientId());
        }

        void onMqttJson(String text) {
            if (!running || !mqttSession.isConnected()) return;
            UdpChannel live = activeChannel;
            if (live != null) live.lastActivityMillis = System.currentTimeMillis();
            Map<String, Object> json = Json.tryParseObject(text);
            if (json == null) return;
            String type = Json.str(json.get("type"), "");
            if ("hello".equals(type)) {
                if ("udp".equals(Json.str(json.get("transport"), ""))) {
                    activateUdp(json);
                } else {
                    LOGGER.debug(
                            "忽略非 udp transport 的 MQTT hello: clientId={}", mqttSession.clientId());
                }
                return;
            }
            UdpChannel ch = activeChannel;
            if (ch != null && ch.session != null) {
                ch.session.onJson(json);
            }
        }

        synchronized void activateUdp(Map<String, Object> helloJson) {
            closeActiveChannel();
            if (!running || !mqttSession.isConnected()) return;
            if (!guard.tryAcquire()) {
                LOGGER.warn("xiaozhi MQTT+UDP 会话被拒（已达并发上限）: {}", mqttSession.clientId());
                return;
            }
            UdpChannel ch = null;
            try {
                byte[] key = XiaozhiUdpCodec.newKey();
                while (ch == null) {
                    int candidateSsrc = ThreadLocalRandom.current().nextInt();
                    if (candidateSsrc == 0) continue;
                    UdpChannel candidate =
                            new UdpChannel(
                                    candidateSsrc, key, XiaozhiUdpCodec.newNonce(candidateSsrc));
                    if (channelsBySsrc.putIfAbsent(candidateSsrc, candidate) == null) {
                        ch = candidate;
                    }
                }

                final UdpChannel channelRef = ch;
                final String serverHost = resolvePublicHost(mqttSession);
                String reply = replyTopic;

                XiaozhiSession session =
                        new XiaozhiSession(
                                vad,
                                asr,
                                llm,
                                tts,
                                properties,
                                emotionResolver,
                                "mqtt:" + mqttSession.clientId(),
                                1,
                                (sessId, ignoredVersion) ->
                                        buildServerHello(sessId, channelRef, serverHost),
                                new XiaozhiSession.Output() {
                                    @Override
                                    public void sendText(String jsonText) {
                                        if (channelRef.active && mqttSession.isConnected()) {
                                            mqttSession.publish(
                                                    reply,
                                                    jsonText.getBytes(StandardCharsets.UTF_8),
                                                    0,
                                                    false);
                                        }
                                    }

                                    @Override
                                    public void sendAudio(
                                            byte[] opusPacket, int timestampMs, int binaryVersion) {
                                        sendUdpAudio(channelRef, opusPacket, timestampMs);
                                    }

                                    @Override
                                    public void onPeerGoodbye() {
                                        closeActiveChannel();
                                    }
                                });
                ch.session = session;
                this.activeChannel = ch;
                // 触发 onHello：经 Output.sendText 把 UDP 协商参数以 MQTT PUBLISH 发回设备
                session.onJson(helloJson);
            } catch (Throwable t) {
                LOGGER.warn("建立 xiaozhi MQTT+UDP 会话失败: {}", t.toString());
                if (ch != null) {
                    ch.active = false;
                    channelsBySsrc.remove(ch.ssrc, ch);
                    if (ch.session != null) ch.session.close();
                    ch.releaseGuardOnce();
                } else {
                    guard.release();
                }
                this.activeChannel = null;
            }
        }

        synchronized void closeActiveChannel() {
            UdpChannel ch = activeChannel;
            activeChannel = null;
            if (ch == null) return;
            ch.active = false;
            channelsBySsrc.remove(ch.ssrc, ch);
            if (ch.session != null) ch.session.close();
            ch.releaseGuardOnce();
        }
    }
}
