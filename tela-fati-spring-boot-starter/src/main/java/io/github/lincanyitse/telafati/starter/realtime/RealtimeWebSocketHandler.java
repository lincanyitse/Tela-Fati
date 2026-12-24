package io.github.lincanyitse.telafati.starter.realtime;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.codec.AudioResampler;
import io.github.lincanyitse.telafati.codec.ResampleBackend;
import io.github.lincanyitse.telafati.event.TextEvent;
import io.github.lincanyitse.telafati.event.ToolCallEvent;
import io.github.lincanyitse.telafati.event.VadEvent;
import io.github.lincanyitse.telafati.json.Json;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.local.PcmTtsEngine;
import io.github.lincanyitse.telafati.starter.ChatSession;
import io.github.lincanyitse.telafati.starter.EngineSessionGuard;
import io.github.lincanyitse.telafati.starter.TelaFatiPipeline;
import io.github.lincanyitse.telafati.starter.VoicePipeline;
import io.github.lincanyitse.telafati.starter.WsSessionSupport;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.SubmissionPublisher;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

/**
 * OpenAI Realtime 兼容 WebSocket 端点（{@code /v1/realtime}）。 一条连接 = 一条本地语音会话：上行默认 24kHz PCM16 经有状态重采样到
 * 16kHz；默认保持 {@code server_vad} 自动 VAD 切句回答（{@link VoicePipeline}），当 {@code turn_detection} 设为
 * {@code null}（手动模式） 或配置了 {@code tools} 时切换为手动缓冲 / 带工具感知的回答通道，支持 {@code
 * input_audio_buffer.commit}/{@code clear}、{@code response.create}、{@code
 * conversation.item.create}（含 {@code function_call_output}）与 function calling 事件闭环。
 */
public class RealtimeWebSocketHandler extends TextWebSocketHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(RealtimeWebSocketHandler.class);
    private static final String ATTR_CONN = "tela-realtime-connection";
    private static final String ATTR_TEXT_BUF = "tela-realtime-text-buf";

    /** 单条文本消息上限（字符）：覆盖长 instructions / tools 与数百毫秒级 Base64 音频块。 */
    public static final int MAX_TEXT_MESSAGE_CHARS = 15 * 1024 * 1024;

    /** 协议固定采样率（Hz）：上行入站与下行出站的 Realtime 音频均按 24kHz。 */
    public static final int PROTOCOL_RATE = 24000;

    /** 引擎采样率（Hz）：送 VAD/ASR 的内部采样率。 */
    public static final int ENGINE_RATE = 16000;

    /** 手动模式输入缓冲上限：60 秒 16kHz PCM16。 */
    static final int MANUAL_BUFFER_MAX_BYTES = ENGINE_RATE * 2 * 60;

    private final StreamingVadEngine vad;
    private final AsrEngine asr;
    private final StreamingLlmEngine llm;
    private final StreamingTtsEngine ttsPcm;
    private final String apiKey;
    private final String modelName;
    private final EngineSessionGuard guard;
    private final ResampleBackend resampleBackend;

    /**
     * 创建处理器（兼容旧签名），重采样后端取 {@code ResampleBackend.AUTO}。
     *
     * @param vad 流式 VAD 引擎
     * @param asr ASR 引擎
     * @param llm 流式 LLM 引擎
     * @param tts 流式 TTS 引擎
     * @param ttsSampleRate TTS 采样率提示，当前不生效（内部固定 24kHz）
     * @param apiKey Bearer 鉴权密钥（空表示不鉴权）
     * @param modelName session.created 下发的模型名
     * @param guard 引擎会话守卫（并发上限）
     */
    public RealtimeWebSocketHandler(
            StreamingVadEngine vad,
            AsrEngine asr,
            StreamingLlmEngine llm,
            StreamingTtsEngine tts,
            int ttsSampleRate,
            String apiKey,
            String modelName,
            EngineSessionGuard guard) {
        this(vad, asr, llm, tts, apiKey, modelName, guard, ResampleBackend.AUTO);
    }

    /**
     * 创建处理器。
     *
     * @param vad 流式 VAD 引擎
     * @param asr ASR 引擎
     * @param llm 流式 LLM 引擎
     * @param tts 流式 TTS 引擎（任意编码输出，经 {@code PcmTtsEngine} 归一化为 24kHz PCM）
     * @param apiKey Bearer 鉴权密钥（空表示不鉴权）
     * @param modelName session.created 下发的模型名
     * @param guard 引擎会话守卫（并发上限）
     * @param resampleBackend 重采样后端（{@code null} 取 AUTO）
     */
    public RealtimeWebSocketHandler(
            StreamingVadEngine vad,
            AsrEngine asr,
            StreamingLlmEngine llm,
            StreamingTtsEngine tts,
            String apiKey,
            String modelName,
            EngineSessionGuard guard,
            ResampleBackend resampleBackend) {
        this.vad = vad;
        this.asr = asr;
        this.llm = llm;
        this.ttsPcm = PcmTtsEngine.ensurePcm(tts, PROTOCOL_RATE);
        this.apiKey = WsSessionSupport.normalizeApiKey(apiKey);
        this.modelName = modelName == null ? "tela-fati" : modelName;
        this.guard = guard;
        this.resampleBackend = resampleBackend == null ? ResampleBackend.AUTO : resampleBackend;
    }

    @Override
    public boolean supportsPartialMessages() {
        return true;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        if (!WsSessionSupport.isBearerAuthorized(session, apiKey)) {
            send(session, RealtimeServerProtocol.error("invalid_api_key", "Authorization 校验失败"));
            session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }
        session.setTextMessageSizeLimit(MAX_TEXT_MESSAGE_CHARS);
        session.setBinaryMessageSizeLimit(MAX_TEXT_MESSAGE_CHARS);
        if (!guard.tryAcquire()) {
            send(session, RealtimeServerProtocol.error("server_busy", "当前会话数已达上限，请稍后重试"));
            session.close(CloseStatus.SERVICE_OVERLOAD);
            return;
        }
        try {
            Connection connection = new Connection(session);
            session.getAttributes().put(ATTR_CONN, connection);
            connection.start();
            send(session, RealtimeServerProtocol.sessionCreated(connection.sessionId, modelName));
            LOGGER.info("realtime 会话建立: {}", session.getId());
        } catch (Throwable t) {
            session.getAttributes().remove(ATTR_CONN);
            guard.release();
            throw t;
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        Connection connection = (Connection) session.getAttributes().get(ATTR_CONN);
        if (connection == null) return;
        String payload = assembleTextPayload(session, message);
        if (payload == null) return;
        RealtimeServerProtocol.ClientEvent event = RealtimeServerProtocol.parseClientEvent(payload);
        if (event instanceof RealtimeServerProtocol.ClientEvent.SessionUpdate update) {
            connection.onSessionUpdate(update);
        } else if (event instanceof RealtimeServerProtocol.ClientEvent.AudioAppend append) {
            connection.onAudio(append.pcm24k());
        } else if (event instanceof RealtimeServerProtocol.ClientEvent.InputAudioCommit) {
            connection.requestCommit();
        } else if (event instanceof RealtimeServerProtocol.ClientEvent.InputAudioClear) {
            connection.clearAudioBuffer();
        } else if (event instanceof RealtimeServerProtocol.ClientEvent.ResponseCreate create) {
            connection.requestResponseCreate(create.responseOverrides());
        } else if (event
                instanceof RealtimeServerProtocol.ClientEvent.ConversationItemCreate itemCreate) {
            connection.onConversationItemCreate(itemCreate);
        } else if (event instanceof RealtimeServerProtocol.ClientEvent.ResponseCancel) {
            connection.responseCancel();
        } else if (event instanceof RealtimeServerProtocol.ClientEvent.Unknown unknown) {
            LOGGER.debug("忽略未识别 realtime 事件: {}", unknown.type());
            connection.sendEvent(
                    RealtimeServerProtocol.error("unknown_event", "未识别事件: " + unknown.type()));
        }
    }

    private String assembleTextPayload(WebSocketSession session, TextMessage message) {
        String chunk = message.getPayload();
        if (chunk.length() > MAX_TEXT_MESSAGE_CHARS) {
            closeOversized(session);
            return null;
        }
        if (message.isLast() && !session.getAttributes().containsKey(ATTR_TEXT_BUF)) {
            return chunk;
        }
        StringBuilder buf =
                (StringBuilder)
                        session.getAttributes()
                                .computeIfAbsent(ATTR_TEXT_BUF, key -> new StringBuilder());
        if (buf.length() + chunk.length() > MAX_TEXT_MESSAGE_CHARS) {
            session.getAttributes().remove(ATTR_TEXT_BUF);
            closeOversized(session);
            return null;
        }
        buf.append(chunk);
        if (!message.isLast()) return null;
        session.getAttributes().remove(ATTR_TEXT_BUF);
        return buf.toString();
    }

    private static void closeOversized(WebSocketSession session) {
        try {
            session.close(CloseStatus.TOO_BIG_TO_PROCESS);
        } catch (Exception ignored) {
            // 超限关闭失败时连接随后仍会断开
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        session.getAttributes().remove(ATTR_TEXT_BUF);
        Connection connection = (Connection) session.getAttributes().remove(ATTR_CONN);
        if (connection != null) {
            connection.close();
            guard.release();
        }
        LOGGER.info("realtime 会话结束: {} ({})", session.getId(), status);
    }

    private static void send(WebSocketSession session, String json) {
        WsSessionSupport.sendQuietly(session, json, "realtime");
    }

    private final class Connection {
        private static final String MODE_MANUAL = "manual";
        private static final String MODE_TOOL_VAD = "tool-vad";
        private static final String MODE_DEFAULT_VAD = "default-vad";

        final String sessionId = RealtimeServerProtocol.newId("sess");
        final ChatSession chat = new ChatSession(llm);
        private final WebSocketSession session;
        private final ExecutorService micExecutor;
        private final SubmissionPublisher<byte[]> mic;
        private final AudioResampler resampler;
        private final TelaFatiPipeline directPipeline = new TelaFatiPipeline(llm, ttsPcm);
        private final ExecutorService requestExecutor;
        private final ExecutorService responseExecutor;

        private volatile String currentResponseId;
        private volatile Flow.Subscription downstream;
        private volatile Flow.Subscription activeManualResponse;
        private volatile Flow.Subscription vadToolSubscription;
        private volatile CountDownLatch activeResponseLatch;
        private volatile boolean currentResponseIsManual;
        private volatile boolean closed;
        private int oddByte = -1;

        // 以下可变状态均在 synchronized(this) 保护下读写；Socket 写出不在持锁期间执行
        private boolean manualTurnMode;
        private Map<String, Object> turnDetectionCfg;
        private List<Map<String, Object>> sessionTools;
        private Object sessionToolChoice;
        private String sessionInstructions;
        private String sessionVoice;
        private String lastModeKey = MODE_DEFAULT_VAD;
        private long generation;
        private String lastCommittedItemId;
        private final ByteArrayOutputStream manualPcm16 = new ByteArrayOutputStream();
        private final List<Map<String, Object>> conversation = new ArrayList<>();
        private boolean conversationSeeded;

        Connection(WebSocketSession session) {
            this.session = session;
            this.micExecutor =
                    Executors.newSingleThreadExecutor(
                            Thread.ofPlatform()
                                    .name("tela-realtime-mic-" + session.getId())
                                    .daemon(true)
                                    .factory());
            this.mic = new SubmissionPublisher<>(micExecutor, 512);
            this.resampler = new AudioResampler(PROTOCOL_RATE, ENGINE_RATE, 1, resampleBackend, -1);
            this.requestExecutor =
                    Executors.newSingleThreadExecutor(
                            Thread.ofPlatform()
                                    .name("tela-realtime-req-" + session.getId())
                                    .daemon(true)
                                    .factory());
            this.responseExecutor =
                    Executors.newSingleThreadExecutor(
                            Thread.ofPlatform()
                                    .name("tela-realtime-resp-" + session.getId())
                                    .daemon(true)
                                    .factory());
        }

        synchronized void start() {
            if (!closed) startDefaultAutoPipelineLocked(generation);
        }

        void sendEvent(String json) {
            send(session, json);
        }

        // ---------------- session.update 与监听模式切换 ----------------

        void onSessionUpdate(RealtimeServerProtocol.ClientEvent.SessionUpdate u) {
            String modeCancelledId = null;
            Map<String, Object> snapshot;
            synchronized (this) {
                if (closed) return;
                if (u.instructions() != null) {
                    chat.setSystemPrompt(u.instructions());
                    sessionInstructions = u.instructions();
                }
                if (u.voice() != null) sessionVoice = u.voice();
                if (u.hasTurnDetection()) {
                    if (u.turnDetection() == null) {
                        manualTurnMode = true;
                        turnDetectionCfg = null;
                    } else if (u.turnDetection() instanceof Map<?, ?> m) {
                        Map<String, Object> copy = new LinkedHashMap<>();
                        for (Map.Entry<?, ?> e : m.entrySet()) {
                            if (e.getKey() != null)
                                copy.put(String.valueOf(e.getKey()), e.getValue());
                        }
                        turnDetectionCfg = copy;
                        manualTurnMode = false;
                    } else {
                        LOGGER.debug("忽略非法 turn_detection 类型: {}", u.turnDetection());
                    }
                }
                if (u.hasTools()) sessionTools = u.tools() == null ? List.of() : u.tools();
                if (u.hasToolChoice()) sessionToolChoice = u.toolChoice();
                String newModeKey = computeModeKeyLocked();
                if (!newModeKey.equals(lastModeKey)) {
                    modeCancelledId = switchModeLocked(newModeKey);
                }
                snapshot = sessionSnapshotLocked();
            }
            if (modeCancelledId != null) {
                sendEvent(RealtimeServerProtocol.responseDone(modeCancelledId, "cancelled"));
            }
            sendEvent(RealtimeServerProtocol.sessionUpdated(sessionId, snapshot));
        }

        private String computeModeKeyLocked() {
            if (manualTurnMode) return MODE_MANUAL;
            return (sessionTools != null && !sessionTools.isEmpty())
                    ? MODE_TOOL_VAD
                    : MODE_DEFAULT_VAD;
        }

        private Map<String, Object> sessionSnapshotLocked() {
            Map<String, Object> snap = new LinkedHashMap<>();
            if (sessionInstructions != null) snap.put("instructions", sessionInstructions);
            if (sessionTools != null) snap.put("tools", sessionTools);
            if (sessionToolChoice != null) snap.put("tool_choice", sessionToolChoice);
            if (manualTurnMode) {
                snap.put("turn_detection", null);
            } else if (turnDetectionCfg != null) {
                snap.put("turn_detection", new LinkedHashMap<>(turnDetectionCfg));
            }
            return snap;
        }

        /** 切换监听管线并在锁内原子取消旧的进行中回答；返回被中断回答的 id（供锁外发 cancelled），无则 null。 */
        private String switchModeLocked(String modeKey) {
            Flow.Subscription oldDown = downstream;
            Flow.Subscription oldToolVad = vadToolSubscription;
            downstream = null;
            vadToolSubscription = null;

            String cancelledId = null;
            if (currentResponseId != null) {
                cancelledId = currentResponseId;
                currentResponseId = null;
                currentResponseIsManual = false;
            }
            Flow.Subscription manualSub = activeManualResponse;
            CountDownLatch latch = activeResponseLatch;
            activeManualResponse = null;
            activeResponseLatch = null;

            generation++;
            long myGen = generation;
            lastModeKey = modeKey;

            if (oldDown != null) oldDown.cancel();
            if (oldToolVad != null) oldToolVad.cancel();
            if (manualSub != null) manualSub.cancel();
            if (latch != null) latch.countDown();

            if (MODE_TOOL_VAD.equals(modeKey)) {
                startToolVadPipelineLocked(myGen);
            } else if (MODE_DEFAULT_VAD.equals(modeKey)) {
                startDefaultAutoPipelineLocked(myGen);
            }
            return cancelledId;
        }

        private boolean isGenerationActive(long myGen) {
            synchronized (this) {
                return !closed && generation == myGen;
            }
        }

        private void startDefaultAutoPipelineLocked(long myGen) {
            if (closed) return;
            VoicePipeline voice = new VoicePipeline(vad, asr, llm, ttsPcm, chat);
            voice.listenAndRespond(
                            mic,
                            new VoicePipeline.Callbacks(
                                    text -> {
                                        if (!isGenerationActive(myGen)) return;
                                        synchronized (this) {
                                            manualPcm16.reset();
                                        }
                                        sendEvent(
                                                RealtimeServerProtocol.transcriptionCompleted(
                                                        text));
                                    },
                                    () -> {
                                        if (isGenerationActive(myGen))
                                            finishAutoResponse("cancelled");
                                    },
                                    () -> {
                                        if (isGenerationActive(myGen))
                                            sendEvent(RealtimeServerProtocol.speechStarted());
                                    },
                                    () -> {
                                        if (isGenerationActive(myGen))
                                            sendEvent(RealtimeServerProtocol.speechStopped());
                                    },
                                    () -> {
                                        String rid = null;
                                        synchronized (this) {
                                            if (closed || generation != myGen) return;
                                            // 手动/工具计划回答占用中时不得劫持其 response id，避免其 response.done 丢失
                                            if (currentResponseId != null
                                                    && currentResponseIsManual) {
                                                return;
                                            }
                                            currentResponseId =
                                                    RealtimeServerProtocol.newId("resp");
                                            currentResponseIsManual = false;
                                            rid = currentResponseId;
                                        }
                                        sendEvent(RealtimeServerProtocol.responseCreated(rid));
                                    },
                                    () -> {
                                        if (isGenerationActive(myGen))
                                            finishAutoResponse("completed");
                                    },
                                    err -> {
                                        if (!isGenerationActive(myGen)) return;
                                        LOGGER.warn("realtime 自动回合失败: {}", err.toString());
                                        sendEvent(
                                                RealtimeServerProtocol.error(
                                                        "pipeline_error",
                                                        String.valueOf(err.getMessage())));
                                        finishAutoResponse("failed");
                                    }))
                    .subscribe(autoPipelineSubscriber(myGen));
        }

        private Flow.Subscriber<byte[]> autoPipelineSubscriber(long myGen) {
            return new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    synchronized (Connection.this) {
                        if (closed || generation != myGen) {
                            subscription.cancel();
                            return;
                        }
                        downstream = subscription;
                    }
                    subscription.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(byte[] chunk) {
                    String responseId;
                    synchronized (Connection.this) {
                        if (closed || generation != myGen || currentResponseIsManual) return;
                        responseId = currentResponseId;
                    }
                    if (responseId != null && chunk != null && chunk.length > 0) {
                        sendEvent(RealtimeServerProtocol.audioDelta(responseId, chunk));
                    }
                }

                @Override
                public void onError(Throwable throwable) {
                    if (isGenerationActive(myGen)) {
                        LOGGER.warn("realtime 管线错误: {}", throwable.toString());
                        sendEvent(
                                RealtimeServerProtocol.error(
                                        "pipeline_error", String.valueOf(throwable.getMessage())));
                    }
                }

                @Override
                public void onComplete() {
                    LOGGER.debug("realtime 自动管线完成: {}", session.getId());
                }
            };
        }

        private void startToolVadPipelineLocked(long myGen) {
            if (closed) return;
            vad.detectEvents(mic)
                    .subscribe(
                            new Flow.Subscriber<VadEvent>() {
                                @Override
                                public void onSubscribe(Flow.Subscription subscription) {
                                    synchronized (Connection.this) {
                                        if (closed || generation != myGen) {
                                            subscription.cancel();
                                            return;
                                        }
                                        vadToolSubscription = subscription;
                                    }
                                    subscription.request(Long.MAX_VALUE);
                                }

                                @Override
                                public void onNext(VadEvent event) {
                                    if (event == null || !isGenerationActive(myGen)) return;
                                    switch (event.type()) {
                                        case SPEECH_START -> {
                                            sendEvent(RealtimeServerProtocol.speechStarted());
                                            cancelActiveResponse();
                                        }
                                        case SPEECH_END ->
                                                sendEvent(RealtimeServerProtocol.speechStopped());
                                        case SPEECH_SEGMENT -> {
                                            SpeechSegment seg = event.segment();
                                            if (seg != null) submitAutoToolSegment(seg, myGen);
                                        }
                                        default -> {
                                            // 其它 VAD 事件忽略
                                        }
                                    }
                                }

                                @Override
                                public void onError(Throwable throwable) {
                                    if (isGenerationActive(myGen)) {
                                        LOGGER.warn(
                                                "realtime 工具 VAD 流错误: {}", throwable.toString());
                                    }
                                }

                                @Override
                                public void onComplete() {
                                    LOGGER.debug("realtime 工具 VAD 流完成: {}", session.getId());
                                }
                            });
        }

        private void submitAutoToolSegment(SpeechSegment seg, long myGen) {
            try {
                requestExecutor.execute(() -> {
                    if (!isGenerationActive(myGen)) return;
                    String text = safeTranscribe(seg.pcm(), seg.sampleRate());
                    if (text == null || closed || !isGenerationActive(myGen)) return;
                    String itemId = RealtimeServerProtocol.newId("item");
                    sendEvent(RealtimeServerProtocol.transcriptionCompleted(itemId, text));
                    ResponsePlan plan;
                    boolean noInput;
                    cancelActiveResponse();
                    synchronized (this) {
                        appendRoleTextLocked("user", text);
                        boolean autoCreate =
                                turnDetectionCfg == null
                                        || !Boolean.FALSE.equals(
                                                turnDetectionCfg.get("create_response"));
                        plan = autoCreate ? buildResponsePlanLocked(Map.of()) : null;
                        noInput = autoCreate && plan == null;
                    }
                    if (noInput) {
                        sendNoInputError();
                        return;
                    }
                    emitCreatedAndEnqueue(plan);
                });
            } catch (Throwable t) {
                if (!closed) LOGGER.debug("realtime 丢弃语音段任务: {}", t.getMessage());
            }
        }

        // ---------------- 音频缓冲与 commit / clear ----------------

        void onAudio(byte[] pcm24k) {
            byte[] pcm16k;
            boolean manual;
            synchronized (this) {
                if (closed || pcm24k == null || pcm24k.length == 0) return;
                try {
                    byte[] data = pcm24k;
                    if (oddByte >= 0) {
                        byte[] merged = new byte[pcm24k.length + 1];
                        merged[0] = (byte) oddByte;
                        System.arraycopy(pcm24k, 0, merged, 1, pcm24k.length);
                        data = merged;
                        oddByte = -1;
                    }
                    if ((data.length & 1) != 0) {
                        oddByte = data[data.length - 1] & 0xFF;
                        data = Arrays.copyOf(data, data.length - 1);
                    }
                    if (data.length == 0) return;
                    pcm16k = resampler.process(data);
                    if (pcm16k.length == 0 || closed) return;
                    manual = manualTurnMode;
                } catch (Throwable t) {
                    LOGGER.warn("realtime 输入音频重采样失败: {}", t.getMessage());
                    return;
                }
            }
            // 锁外提交：mic.submit 在缓冲满时会阻塞，若持有 Connection 锁会与 VAD 回调互锁
            if (manual) {
                // 与 commit/clear 共用同一串行 requestExecutor 队列，保证按 WS 帧到达顺序写入，避免 clear 迟到重置误删后续音频
                try {
                    requestExecutor.execute(() -> {
                        synchronized (Connection.this) {
                            if (closed) return;
                            if (manualPcm16.size() + pcm16k.length > MANUAL_BUFFER_MAX_BYTES) {
                                sendEvent(
                                        RealtimeServerProtocol.error(
                                                "invalid_request_error",
                                                "input_audio_buffer_overflow",
                                                "手动模式音频缓冲超过 60 秒上限"));
                                manualPcm16.reset();
                                return;
                            }
                            manualPcm16.write(pcm16k, 0, pcm16k.length);
                        }
                    });
                } catch (RuntimeException e) {
                    if (!closed) {
                        LOGGER.debug("手动音频写入任务提交失败（连接关闭中）: {}", e.getMessage());
                    }
                }
            } else {
                try {
                    mic.submit(pcm16k);
                } catch (IllegalStateException closedPublisher) {
                    // 连接关闭期间迟到音频忽略
                }
            }
        }

        void requestCommit() {
            try {
                requestExecutor.execute(this::executeCommit);
            } catch (RuntimeException e) {
                if (!closed) LOGGER.debug("commit 任务提交失败（连接关闭中）: {}", e.getMessage());
            }
        }

        private void executeCommit() {
            byte[] pcm;
            synchronized (this) {
                if (closed) return;
                pcm = manualPcm16.toByteArray();
                manualPcm16.reset();
            }
            if (pcm.length < 2) {
                sendEvent(
                        RealtimeServerProtocol.error(
                                "invalid_request_error",
                                "input_audio_buffer_empty",
                                "输入音频缓冲为空，无法提交 commit"));
                return;
            }
            String itemId = RealtimeServerProtocol.newId("item");
            String prevId;
            synchronized (this) {
                prevId = lastCommittedItemId;
                lastCommittedItemId = itemId;
            }

            String text = safeTranscribe(pcm, ENGINE_RATE);
            if (closed) return;
            sendEvent(RealtimeServerProtocol.inputAudioBufferCommitted(itemId, prevId));
            if (text == null) return;
            sendEvent(RealtimeServerProtocol.transcriptionCompleted(itemId, text));
            if (!text.isEmpty()) {
                synchronized (this) {
                    appendRoleTextLocked("user", text);
                }
            }
        }

        private String safeTranscribe(byte[] pcm16, int sampleRate) {
            long durationMs = pcm16.length / 2L * 1000L / Math.max(1, sampleRate);
            try {
                String r = asr.transcribe(new SpeechSegment(pcm16, sampleRate, 0, durationMs));
                return r == null ? "" : r.strip();
            } catch (Throwable t) {
                LOGGER.warn("realtime ASR 识别失败: {}", t.toString());
                if (!closed) {
                    sendEvent(
                            RealtimeServerProtocol.error(
                                    "transcription_failed",
                                    "识别输入音频失败: " + String.valueOf(t.getMessage())));
                }
                return null;
            }
        }

        void clearAudioBuffer() {
            try {
                requestExecutor.execute(() -> {
                    synchronized (this) {
                        if (closed) return;
                        manualPcm16.reset();
                    }
                    sendEvent(RealtimeServerProtocol.inputAudioBufferCleared());
                });
            } catch (RuntimeException e) {
                if (!closed) LOGGER.debug("clear 任务提交失败（连接关闭中）: {}", e.getMessage());
            }
        }

        // ---------------- conversation.item.create ----------------

        void onConversationItemCreate(
                RealtimeServerProtocol.ClientEvent.ConversationItemCreate ev) {
            Map<String, Object> item = ev.item();
            String type = Json.str(item.get("type"), "");
            String itemId = Json.str(item.get("id"), null);
            if (itemId == null || itemId.isEmpty()) itemId = RealtimeServerProtocol.newId("item");

            Map<String, Object> itemOut = new LinkedHashMap<>(item);
            itemOut.put("id", itemId);
            itemOut.put("object", "realtime.item");
            itemOut.put("status", "completed");

            switch (type) {
                case "function_call_output" -> {
                    String callId = Json.str(item.get("call_id"), null);
                    if (callId == null || callId.isEmpty()) {
                        sendEvent(
                                RealtimeServerProtocol.error(
                                        "invalid_request_error",
                                        "invalid_item",
                                        "function_call_output 缺少 call_id"));
                        return;
                    }
                    Object outObj = item.get("output");
                    String output =
                            outObj instanceof String s
                                    ? s
                                    : (outObj == null ? "" : Json.stringify(outObj));
                    itemOut.put("call_id", callId);
                    itemOut.put("output", output);
                    synchronized (this) {
                        if (closed) return;
                        Map<String, Object> toolMsg = new LinkedHashMap<>();
                        toolMsg.put("role", "tool");
                        toolMsg.put("tool_call_id", callId);
                        toolMsg.put("content", output);
                        conversation.add(toolMsg);
                    }
                }
                case "message" -> {
                    String role = Json.str(item.get("role"), "user");
                    String text = extractContentText(item.get("content"));
                    synchronized (this) {
                        if (closed) return;
                        if (!text.isEmpty()) {
                            if ("user".equals(role)) appendRoleTextLocked("user", text);
                            else if ("assistant".equals(role))
                                appendRoleTextLocked("assistant", text);
                            else if ("system".equals(role)) {
                                // system 消息并入会话 system 指令，保证模型上下文与回执一致
                                sessionInstructions =
                                        sessionInstructions == null || sessionInstructions.isEmpty()
                                                ? text
                                                : sessionInstructions + "\n" + text;
                                chat.setSystemPrompt(sessionInstructions);
                            }
                        }
                    }
                }
                case "function_call" -> {
                    String callId = Json.str(item.get("call_id"), null);
                    String name = Json.str(item.get("name"), "");
                    String args = Json.str(item.get("arguments"), "{}");
                    if (callId != null && !callId.isEmpty()) {
                        synchronized (this) {
                            appendAssistantToolCallsLocked(
                                    "", List.of(new ToolCallEvent(callId, name, args, 0)));
                        }
                    }
                }
                default -> {
                    // 其它 item 类型宽容回显 added/done，不改写本地上下文
                }
            }
            sendEvent(RealtimeServerProtocol.conversationItemAdded(itemOut, ev.previousItemId()));
            sendEvent(RealtimeServerProtocol.conversationItemDone(itemOut, ev.previousItemId()));
        }

        private static String extractContentText(Object content) {
            if (content instanceof String s) return s;
            StringBuilder sb = new StringBuilder();
            if (content instanceof List<?> list) {
                for (Object o : list) {
                    Map<String, Object> part = Json.asObject(o);
                    if (part == null) continue;
                    String text = Json.str(part.get("text"), null);
                    if (text != null) sb.append(text);
                }
            }
            return sb.toString();
        }

        private void seedConversationIfNeededLocked() {
            if (conversationSeeded) return;
            for (Map<String, String> h : chat.history()) {
                Map<String, Object> copy = new LinkedHashMap<>(h);
                conversation.add(copy);
            }
            conversationSeeded = true;
        }

        private void appendRoleTextLocked(String role, String text) {
            seedConversationIfNeededLocked();
            Map<String, Object> msg = new LinkedHashMap<>();
            msg.put("role", role);
            msg.put("content", text);
            conversation.add(msg);
        }

        private void appendAssistantToolCallsLocked(String text, List<ToolCallEvent> calls) {
            seedConversationIfNeededLocked();
            Map<String, Object> msg = new LinkedHashMap<>();
            msg.put("role", "assistant");
            msg.put("content", text == null || text.isEmpty() ? null : text);
            List<Map<String, Object>> tcList = new ArrayList<>();
            for (int i = 0; i < calls.size(); i++) {
                ToolCallEvent tc = calls.get(i);
                String id = resolveCallId(tc, i);
                Map<String, Object> fn = new LinkedHashMap<>();
                fn.put("name", tc.name());
                fn.put("arguments", tc.arguments());
                Map<String, Object> call = new LinkedHashMap<>();
                call.put("id", id);
                call.put("type", "function");
                call.put("function", fn);
                tcList.add(call);
            }
            msg.put("tool_calls", tcList);
            conversation.add(msg);
        }

        private static String resolveCallId(ToolCallEvent tc, int indexInBatch) {
            if (tc.id() != null && !tc.id().isEmpty()) return tc.id();
            return "call_" + Long.toHexString(System.nanoTime()) + "_" + indexInBatch;
        }

        // ---------------- response.create 与工具事件输出 ----------------

        private record ResponsePlan(
                String responseId,
                Map<String, Object> llmOptions,
                Map<String, Object> ttsOptions,
                CountDownLatch latch) {}

        void requestResponseCreate(Map<String, Object> overrides) {
            Map<String, Object> safeOverrides = overrides == null ? Map.of() : overrides;
            try {
                requestExecutor.execute(() -> {
                    // 与 commit 共用同一串行队列：保证先执行完 commit 的 ASR 追加用户文本后再快照上下文
                    cancelActiveResponse();
                    ResponsePlan plan;
                    synchronized (this) {
                        if (closed) return;
                        plan = buildResponsePlanLocked(safeOverrides);
                    }
                    if (plan == null) {
                        sendNoInputError();
                        return;
                    }
                    emitCreatedAndEnqueue(plan);
                });
            } catch (RuntimeException e) {
                if (!closed) LOGGER.debug("response.create 提交失败（连接关闭中）: {}", e.getMessage());
            }
        }

        /** 须在持有 {@code this} 锁内调用；返回构建好的计划（已占用 currentResponseId），无可用输入上下文返回 null。 */
        private ResponsePlan buildResponsePlanLocked(Map<String, Object> overrides) {
            if (closed || currentResponseId != null) return null;
            seedConversationIfNeededLocked();

            List<Map<String, Object>> msgsSnapshot = new ArrayList<>(conversation);
            List<Object> inputItems = Json.asList(overrides.get("input"));
            if (inputItems != null) {
                for (Object itemObj : inputItems) {
                    Map<String, Object> itemMap = Json.asObject(itemObj);
                    if (itemMap == null || !"message".equals(Json.str(itemMap.get("type"), "")))
                        continue;
                    String text = extractContentText(itemMap.get("content"));
                    if (!text.isEmpty()) {
                        String role = Json.str(itemMap.get("role"), "user");
                        msgsSnapshot.add(Map.of("role", role, "content", text));
                    }
                }
            }
            if (msgsSnapshot.isEmpty()) {
                return null;
            }

            String instructions = Json.str(overrides.get("instructions"), sessionInstructions);
            Object rtToolsObj =
                    overrides.containsKey("tools") ? overrides.get("tools") : sessionTools;
            List<Map<String, Object>> chatTools = toChatCompletionsTools(rtToolsObj);
            Object rtChoiceObj =
                    overrides.containsKey("tool_choice")
                            ? overrides.get("tool_choice")
                            : sessionToolChoice;
            Object chatToolChoice = toChatCompletionsToolChoice(rtChoiceObj);

            Map<String, Object> llmOptions = new LinkedHashMap<>();
            llmOptions.put("messages", msgsSnapshot);
            if (instructions != null && !instructions.isEmpty())
                llmOptions.put("system", instructions);
            if (!chatTools.isEmpty()) llmOptions.put("tools", chatTools);
            if (chatToolChoice != null) llmOptions.put("tool_choice", chatToolChoice);

            Map<String, Object> ttsOptions = new LinkedHashMap<>();
            if (sessionVoice != null && !sessionVoice.isEmpty())
                ttsOptions.put("voice", sessionVoice);

            String responseId = RealtimeServerProtocol.newId("resp");
            CountDownLatch latch = new CountDownLatch(1);
            currentResponseId = responseId;
            currentResponseIsManual = true;
            activeResponseLatch = latch;
            return new ResponsePlan(responseId, llmOptions, ttsOptions, latch);
        }

        private void emitCreatedAndEnqueue(ResponsePlan plan) {
            if (plan == null) return;
            synchronized (this) {
                if (closed || !plan.responseId.equals(currentResponseId)) {
                    plan.latch.countDown();
                    return;
                }
            }
            sendEvent(RealtimeServerProtocol.responseCreated(plan.responseId));
            try {
                responseExecutor.execute(() -> runPlannedResponse(plan));
            } catch (RuntimeException e) {
                plan.latch.countDown();
            }
        }

        private void sendNoInputError() {
            sendEvent(
                    RealtimeServerProtocol.error(
                            "invalid_request_error",
                            "no_input",
                            "当前会话没有可用输入上下文，无法触发回复（请先提交音频或创建用户消息）"));
        }

        private void runPlannedResponse(ResponsePlan plan) {
            synchronized (this) {
                if (closed || !plan.responseId.equals(currentResponseId)) {
                    plan.latch.countDown();
                    return;
                }
            }
            StringBuffer assistantText = new StringBuffer();
            List<ToolCallEvent> rawCalls = new CopyOnWriteArrayList<>();
            try {
                Flow.Publisher<byte[]> audioStream =
                        directPipeline.speakEvents(
                                llm.chatStream(null, plan.llmOptions),
                                plan.ttsOptions,
                                ev -> {
                                    if (ev instanceof TextEvent te) assistantText.append(te.text());
                                    if (ev instanceof ToolCallEvent tc) rawCalls.add(tc);
                                });
                audioStream.subscribe(plannedResponseSubscriber(plan, rawCalls, assistantText));
            } catch (Throwable t) {
                if (!closed) LOGGER.warn("realtime 手动/工具回复启动失败: {}", t.toString());
                finishPlannedResponse(plan, "failed", rawCalls, assistantText.toString());
            }

            // 阻塞当前单线程 responseExecutor 直至本回答完成/取消（所有取消路径都会释放 latch），保证回答严格串行
            try {
                if (!plan.latch.await(60, TimeUnit.SECONDS)) {
                    LOGGER.warn("realtime 手动/工具回复超时: {}", plan.responseId);
                    Flow.Subscription timedOutSub;
                    synchronized (this) {
                        timedOutSub =
                                plan.responseId.equals(currentResponseId)
                                        ? activeManualResponse
                                        : null;
                    }
                    // 不经 cancelActiveResponse 发 cancelled：交由 finishPlannedResponse 以 failed 认领唯一的
                    // response.done
                    if (timedOutSub != null) timedOutSub.cancel();
                    sendEvent(
                            RealtimeServerProtocol.error(
                                    "pipeline_error", "response_timeout", "回复超过 60 秒未完成"));
                    finishPlannedResponse(plan, "failed", rawCalls, assistantText.toString());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private Flow.Subscriber<byte[]> plannedResponseSubscriber(
                ResponsePlan plan, List<ToolCallEvent> rawCalls, StringBuffer assistantText) {
            return new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    synchronized (Connection.this) {
                        if (closed || !plan.responseId.equals(currentResponseId)) {
                            subscription.cancel();
                            plan.latch.countDown();
                            return;
                        }
                        activeManualResponse = subscription;
                    }
                    subscription.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(byte[] chunk) {
                    synchronized (Connection.this) {
                        if (closed || !plan.responseId.equals(currentResponseId)) return;
                    }
                    if (chunk != null && chunk.length > 0) {
                        sendEvent(RealtimeServerProtocol.audioDelta(plan.responseId, chunk));
                    }
                }

                @Override
                public void onError(Throwable throwable) {
                    if (!closed) {
                        LOGGER.warn("realtime 手动/工具回复流错误: {}", throwable.toString());
                        sendEvent(
                                RealtimeServerProtocol.error(
                                        "pipeline_error", String.valueOf(throwable.getMessage())));
                    }
                    finishPlannedResponse(plan, "failed", rawCalls, assistantText.toString());
                }

                @Override
                public void onComplete() {
                    finishPlannedResponse(plan, "completed", rawCalls, assistantText.toString());
                }
            };
        }

        private void finishPlannedResponse(
                ResponsePlan plan, String status, List<ToolCallEvent> calls, String assistantText) {
            List<Map<String, Object>> outputItems = null;
            synchronized (this) {
                // 原子认领本回答的 response.done 发送权（与 response.cancel 互斥，严格只发一次）
                if (!plan.responseId.equals(currentResponseId)) {
                    plan.latch.countDown();
                    return;
                }
                currentResponseId = null;
                currentResponseIsManual = false;
                activeManualResponse = null;
                activeResponseLatch = null;
                if ("completed".equals(status)) {
                    if (!calls.isEmpty()) {
                        appendAssistantToolCallsLocked(assistantText, calls);
                    } else if (assistantText != null && !assistantText.isEmpty()) {
                        appendRoleTextLocked("assistant", assistantText);
                    }
                }
            }

            try {
                if ("completed".equals(status) && !calls.isEmpty()) {
                    outputItems = new ArrayList<>();
                    for (int i = 0; i < calls.size(); i++) {
                        ToolCallEvent tc = calls.get(i);
                        String callId = resolveCallId(tc, i);
                        String callItemId = RealtimeServerProtocol.newId("item");
                        int outIndex = i;

                        sendEvent(
                                RealtimeServerProtocol.responseOutputItemAdded(
                                        plan.responseId,
                                        outIndex,
                                        buildFunctionCallItem(
                                                callItemId, callId, tc.name(), "", "in_progress")));
                        sendEvent(
                                RealtimeServerProtocol.responseFunctionCallArgumentsDelta(
                                        plan.responseId,
                                        callItemId,
                                        outIndex,
                                        callId,
                                        tc.arguments()));
                        sendEvent(
                                RealtimeServerProtocol.responseFunctionCallArgumentsDone(
                                        plan.responseId,
                                        callItemId,
                                        outIndex,
                                        callId,
                                        tc.name(),
                                        tc.arguments()));
                        Map<String, Object> doneItem =
                                buildFunctionCallItem(
                                        callItemId, callId, tc.name(), tc.arguments(), "completed");
                        sendEvent(
                                RealtimeServerProtocol.responseOutputItemDone(
                                        plan.responseId, outIndex, doneItem));
                        outputItems.add(doneItem);
                    }
                }
                sendEvent(
                        RealtimeServerProtocol.responseDone(plan.responseId, status, outputItems));
            } finally {
                plan.latch.countDown();
            }
        }

        private static Map<String, Object> buildFunctionCallItem(
                String itemId, String callId, String name, String arguments, String status) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", itemId);
            item.put("type", "function_call");
            item.put("object", "realtime.item");
            item.put("status", status);
            item.put("call_id", callId);
            item.put("name", name);
            item.put("arguments", arguments);
            return item;
        }

        // ---------------- 取消与收尾 ----------------

        void responseCancel() {
            cancelActiveResponse();
        }

        /**
         * 立即取消当前活跃回答（不进任务队列排队），并以原子认领方式严格只发一次 {@code response.done(cancelled)}。 默认自动 VAD
         * 模式下取消后重启干净的 VAD 监听流，保持后续可继续对话。
         */
        private void cancelActiveResponse() {
            String manualCancelId = null;
            Flow.Subscription manualSub = null;
            CountDownLatch latch = null;
            Flow.Subscription autoSub = null;

            synchronized (this) {
                if (closed) return;
                if (currentResponseId != null && currentResponseIsManual) {
                    manualCancelId = currentResponseId;
                    currentResponseId = null;
                    currentResponseIsManual = false;
                    manualSub = activeManualResponse;
                    latch = activeResponseLatch;
                    activeManualResponse = null;
                    activeResponseLatch = null;
                } else if (!manualTurnMode && currentResponseId != null && downstream != null) {
                    // 默认自动 VAD 管线：取消并重启 VAD 监听（VoicePipeline 订阅取消会级联终止内部 LLM/TTS）
                    manualCancelId = currentResponseId;
                    currentResponseId = null;
                    autoSub = downstream;
                    downstream = null;
                    generation++;
                }
            }

            if (manualSub != null) manualSub.cancel();
            if (latch != null) latch.countDown();
            if (autoSub != null) {
                autoSub.cancel();
                synchronized (this) {
                    if (!closed && downstream == null) startDefaultAutoPipelineLocked(generation);
                }
            }
            if (manualCancelId != null) {
                sendEvent(RealtimeServerProtocol.responseDone(manualCancelId, "cancelled"));
            }
        }

        private void finishAutoResponse(String status) {
            String id;
            synchronized (this) {
                if (!currentResponseIsManual) {
                    id = currentResponseId;
                    currentResponseId = null;
                } else {
                    id = null;
                }
            }
            if (id != null) sendEvent(RealtimeServerProtocol.responseDone(id, status));
        }

        void close() {
            List<Flow.Subscription> toCancel = new ArrayList<>();
            synchronized (this) {
                if (closed) return;
                closed = true;
                generation++;
                currentResponseId = null;
                currentResponseIsManual = false;
                if (downstream != null) {
                    toCancel.add(downstream);
                    downstream = null;
                }
                if (activeManualResponse != null) {
                    toCancel.add(activeManualResponse);
                    activeManualResponse = null;
                }
                if (vadToolSubscription != null) {
                    toCancel.add(vadToolSubscription);
                    vadToolSubscription = null;
                }
                CountDownLatch latch = activeResponseLatch;
                activeResponseLatch = null;
                if (latch != null) latch.countDown();
            }
            for (Flow.Subscription s : toCancel) s.cancel();
            try {
                mic.close();
            } catch (Throwable ignored) {
                // 关闭阶段忽略 publisher 异常
            }
            resampler.close();
            micExecutor.shutdownNow();
            requestExecutor.shutdownNow();
            responseExecutor.shutdownNow();
        }
    }

    // ---------------- 工具格式转换（Realtime 扁平 -> Chat Completions 嵌套） ----------------

    private static List<Map<String, Object>> toChatCompletionsTools(Object rtToolsObj) {
        List<Object> list = Json.asList(rtToolsObj);
        List<Map<String, Object>> out = new ArrayList<>();
        if (list == null) return out;
        for (Object o : list) {
            Map<String, Object> m = Json.asObject(o);
            if (m == null) continue;
            if (m.get("function") instanceof Map<?, ?>) {
                out.add(m);
                continue;
            }
            String name = Json.str(m.get("name"), null);
            if (name == null || name.isEmpty()) continue;
            Map<String, Object> fn = new LinkedHashMap<>();
            fn.put("name", name);
            String desc = Json.str(m.get("description"), null);
            if (desc != null && !desc.isEmpty()) fn.put("description", desc);
            Object params = m.get("parameters");
            fn.put(
                    "parameters",
                    params instanceof Map<?, ?>
                            ? params
                            : Map.of("type", "object", "properties", Map.of()));
            Map<String, Object> wrapper = new LinkedHashMap<>();
            wrapper.put("type", "function");
            wrapper.put("function", fn);
            out.add(wrapper);
        }
        return out;
    }

    private static Object toChatCompletionsToolChoice(Object rtChoice) {
        if (rtChoice == null) return null;
        if (rtChoice instanceof String s) return s.isEmpty() ? "auto" : s;
        Map<String, Object> m = Json.asObject(rtChoice);
        if (m == null) return null;
        if (m.get("function") instanceof Map<?, ?>) return m;
        String type = Json.str(m.get("type"), "");
        String name = Json.str(m.get("name"), null);
        if ("function".equals(type) && name != null && !name.isEmpty()) {
            Map<String, Object> fn = new LinkedHashMap<>();
            fn.put("name", name);
            Map<String, Object> wrapper = new LinkedHashMap<>();
            wrapper.put("type", "function");
            wrapper.put("function", fn);
            return wrapper;
        }
        return m;
    }
}
