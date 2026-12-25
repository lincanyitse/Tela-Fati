# Tela Fati 系统架构

本文介绍 Tela Fati 当前版本的整体分层、Maven 模块职责与依赖边界、原生 C wrapper 结构、响应式流数据模型以及全双工语音打断机制。

## 目录

- [设计目标与原则](#设计目标与原则)
- [总体分层架构](#总体分层架构)
- [Maven 模块职责与依赖边界](#maven-模块职责与依赖边界)
- [原生 C wrapper 分层与符号隐藏](#原生-c-wrapper-分层与符号隐藏)
- [流式抽象与事件模型](#流式抽象与事件模型)
- [语音流水线与全双工打断状态机](#语音流水线与全双工打断状态机)
- [Spring Boot 装配模型](#spring-boot-装配模型)
- [关键设计取舍](#关键设计取舍)

---

## 设计目标与原则

1. **自造底层轮子**：彻底摆脱 `opus-java` / `opus-java-natives`（缺少部分平台二进制、难以统一编解码参数）与 `jlayer`（仅 MP3 解码且纯 Java 性能有限）。原生编解码与 DSP 通过一层薄薄的、自研的 C wrapper 暴露，Java 侧只通过 **JNA Direct Mapping** 调用 `ta_*` 导出函数。
2. **核心零重型依赖**：SPI 接口模块（`core`、`vad`、`asr`、`llm`、`tts`）零第三方运行时依赖，不绑死 Spring、Reactor、Jackson 或 OkHttp，可嵌入普通 Java 程序、Android/桌面工具或任意框架。
3. **协议与序列化自包含**：JSON 解析/序列化使用 `core` 内自研的 `io.github.lincanyitse.telafati.json.Json`（支持对象、数组、字符串转义、Unicode 十六进制转义、数字、`true/false/null` 与 `Json.at` 路径读取），协议层即使脱离 Spring Boot 默认 Jackson 版本（Spring Boot 4 使用 Jackson 3）也保持一致行为。
4. **面向流与可取消**：引擎流式接口统一返回 JDK 标准 `java.util.concurrent.Flow.Publisher`，取消（`Subscription.cancel()`）能真实中断 HTTP SSE 输入流、WebSocket 连接或当前 TTS 订阅。
5. **供应链可复现**：C 第三方依赖版本集中在 `deps.env`，下载包 SHA256 必须在 `native/cmake/deps.sha256` 白名单中；`tela_audio` 只导出 `ta_*` 符号，不污染全局命名空间，也不依赖第三方动态 DLL。

---

## 总体分层架构

```mermaid
flowchart TB
    subgraph APP["应用与接入层"]
        EX["tela-fati-examples<br/>6 个 CommandLineRunner 演示"]
        WS_R["/v1/realtime<br/>OpenAI Realtime 兼容端点"]
        WS_X["/xiaozhi/v1/<br/>xiaozhi-esp32 v1 端点"]
        APP_CODE["用户自己的 Java / Spring Boot 应用"]
    end

    subgraph ST["编排层 · tela-fati-spring-boot-starter"]
        VP["VoicePipeline<br/>VAD→ASR→LLM→TTS / 全双工打断"]
        TP["TelaFatiPipeline<br/>SentenceSplitter 分句合成"]
        CS["ChatSession / WakeWordGate<br/>EmotionResolver / EngineSessionGuard"]
    end

    subgraph SPI["引擎 SPI 与适配层"]
        VAD["tela-fati-vad<br/>AdaptiveVadEngine / SPI"]
        ASR["tela-fati-asr<br/>AsrEngine SPI"]
        LLM["tela-fati-llm<br/>LlmEngine SPI"]
        TTS["tela-fati-tts<br/>TtsEngine SPI"]
        RAG["tela-fati-rag<br/>EmbeddingEngine / VectorStore / Reranker / HybridKnowledgeBase"]
        LOCAL["tela-fati-local<br/>sherpa-onnx / Ollama / OpenAI / EdgeTTS / PcmTtsEngine / EmbeddingEngine"]
    end

    subgraph CODEC["音频底座 · tela-fati-codec"]
        JWRAP["Java 包装类（AutoCloseable）<br/>Opus / MP3 / Speex / Ogg / AudioResampler / PcmPreprocessor"]
        NA["NativeAudio + TelaAudioLibrary<br/>JNA Direct Mapping + ABI 版本校验"]
    end

    subgraph CORE["基础模型 · tela-fati-core"]
        COREM["TelaEngine / 事件类型 / Pcm16 / WavFile<br/>FlowPublishers / FlowCollectors / SentenceSplitter / Json"]
    end

    subgraph NATIVE["原生动态库 tela_audio（C99，静态内嵌依赖）"]
        CAPI["ta_api.c<br/>句柄生命周期 / 参数分发 / 状态校验"]
        CMOD["codecs: ta_opus / ta_mp3 / ta_speex / ta_wav<br/>dsp: ta_preprocess · resample: ta_resampler"]
        EXT["libopus 1.5.2 · libmp3lame 3.100 · minimp3 CC0<br/>Speex 1.2.1 · SpeexDSP 1.2.1 · libsoxr 0.1.3"]
        CAPI --> CMOD --> EXT
    end

    SHERPA["sherpa-onnx JNI（独立第三方 native）"]

    EX --> WS_R & WS_X
    APP_CODE --> ST
    EX --> ST
    WS_R & WS_X --> ST
    VP --> VAD & ASR & TP
    TP --> LLM & TTS
    ST --> CS
    LOCAL --> VAD & ASR & LLM & TTS & RAG
    LOCAL --> CODEC
    VAD --> COREM
    ASR --> COREM
    LLM --> COREM
    TTS --> COREM
    RAG --> COREM
    JWRAP --> NA --> CAPI
    LOCAL -. "JNA / JNI 调 sherpa 自带库" .-> SHERPA
```

> 注意两条独立的 native 通道：自研音频编解码/DSP 走 **JNA Direct Mapping -> `tela_audio`**；本地神经网络模型推理（silero VAD、SenseVoice/Zipformer ASR、VITS TTS、KWS）走 **sherpa-onnx 自带 JNI**。两者互不强绑：不用本地模型时，`AdaptiveVadEngine` 纯 Java 切句，配合云端或 Ollama LLM + Edge TTS 也能跑通完整语音对话。

---

## Maven 模块职责与依赖边界

根项目 `io.github.lincanyitse:tela-fati-parent:1.0.0-rc1`（`pom` 聚合），包含 **12 个模块**（1 个 BOM + 11 个 JAR 模块）：

| 模块 | packaging | 生产环境编译依赖（不含 JDK 与 test 作用域） | 职责说明 |
| --- | --- | --- | --- |
| `tela-fati-bom` | `pom` | 仅 `dependencyManagement` 导入 `spring-boot-dependencies` | 统一导出 TelaFati 全部模块、`sherpa-onnx-jvm` 及各平台 `sherpa-onnx-native-lib-*`、`jna` 的精确版本 |
| `tela-fati-core` | `jar` | 无 | `TelaEngine`、事件模型（含 `ToolCallEvent`）、`Pcm16`/`PcmFrames`/`SpeechSegment`/`WavFile`、麦克风/扬声器、`FlowPublishers`/`FlowCollectors`、`SentenceSplitter`、`Json` |
| `tela-fati-mqtt` | `jar` | 无（纯 JDK 网络与加密，测试仅 JUnit） | 自研 MQTT 3.1.1 报文编解码（`mqtt.codec`）、内嵌 Broker（`mqtt.broker`）与客户端（`mqtt.client`）、通配符匹配 `MqttTopics`（零第三方运行时依赖） |
| `tela-fati-vad` | `jar` | `core` | `VadEngine`、`StreamingVadEngine`、`KeywordSpotter` SPI；零模型内置 `AdaptiveVadEngine`（能量 dB + 过零率 + 噪声底估计 + pre-roll 缓冲） |
| `tela-fati-asr` | `jar` | `core`（测试仅 JUnit） | `AsrEngine`（`transcribe(SpeechSegment)`，向后兼容新增 `default` 可取消重载与 `supportsStreamingSession`/`openStreamingSession`）、`StreamingAsrEngine`（`Flow` 流式转写接口）与 `StreamingAsrSession`（长连接多轮会话接口） |
| `tela-fati-llm` | `jar` | `core` | `LlmEngine`、`StreamingLlmEngine`（`Flow.Publisher<TelaFatiEvent>` 输出 `LlmDeltaEvent` / `LlmDoneEvent`） |
| `tela-fati-tts` | `jar` | `core` | `TtsEngine`、`StreamingTtsEngine`（声明 `outputEncoding()`、`outputSampleRate()`、`outputChannels()`） |
| `tela-fati-rag` | `jar` | `core`（测试仅 JUnit） | RAG 检索底座：`EmbeddingEngine` / `VectorStore` / `Reranker` / `KnowledgeBase` SPI 与纯 Java 实现 `TextChunker`、`KeywordIndex`（中文 bigram + 英文词 TF-IDF）、`InMemoryVectorStore`（余弦）、`HybridKnowledgeBase`（向量 + 关键词混合）、`WeightedReranker`；零第三方运行时依赖。HTTP Embedding 引擎（`OpenAiEmbeddingEngine`、`OllamaEmbeddingEngine`）位于 `tela-fati-local` |
| `tela-fati-codec` | `jar` | `core`、`net.java.dev.jna:jna` | JNA 绑定与原生加载、`OpusEncoder/Decoder`、`Mp3Encoder/Decoder`、`SpeexEncoder/Decoder`、`AudioResampler`、`PcmPreprocessor`、`OggOpusWriter/Reader`、JAR 内嵌 native 打包 |
| `tela-fati-local` | `jar` | `core`、`vad`、`asr`、`llm`、`tts`、`codec`、`sherpa-onnx-jvm`、按 OS profile 的 `sherpa-onnx-native-lib-*` | sherpa-onnx 本地模型实现、`OllamaLlmEngine`、`OpenAiLlmEngine`、`EdgeTtsEngine`、`PcmTtsEngine`、`ModelFiles` |
| `tela-fati-spring-boot-starter` | `jar` | `core`、`vad`、`asr`、`llm`、`tts`、`codec`、`spring-boot-starter`、`local`（optional）、`mqtt`（optional）、`spring-boot-starter-websocket`（optional）、`spring-boot-configuration-processor`（optional） | 自动装配、`TelaFatiProperties`、`ChatSession`、`TelaFatiPipeline`、`VoicePipeline`、`WakeWordGate`、`EngineSessionGuard`、Realtime 与 xiaozhi 协议端点（含 xiaozhi MQTT+UDP 可选网关） |
| `tela-fati-examples` | `jar`（Spring Boot repackage fat jar） | `spring-boot-starter` + `spring-boot-starter-websocket` + `tela-fati-spring-boot-starter` + `tela-fati-local` + `tela-fati-mqtt` + `tela-fati-codec` | 演示入口与 6 类 `CommandLineRunner`；`-Pall-natives` 可把全部 6 个平台的 sherpa native jar 打入 fat jar |

所有 `tela-fati-*` 模块自身的 `pom.xml` 都显式导入 `tela-fati-bom` 的 `dependencyManagement`，保证即使某个模块被单独构建也不会因缺版本号失败。

依赖方向的约束细节见根目录 [CLAUDE.md](../CLAUDE.md#目录职责与模块依赖边界) 与 [贡献指南](../CONTRIBUTING.md)。

---

## 原生 C wrapper 分层与符号隐藏

`native/` 目录结构：

```text
native/
├── CMakeLists.txt               # 读取 ../deps.env 版本；定义 tela_audio 共享库与 test_ta；严格告警；生成导出表
├── cmake/
│   ├── ThirdParty.cmake         # 下载/缓存解压第三方源码（强制 SHA256），定制静态目标 ta_lame / ta_speex / ta_speexdsp，add_subdirectory 构建 opus/soxr
│   ├── config.h.in              # 为 LAME/Speex 生成的精简 config.h 模板
│   └── deps.sha256              # 归档名 -> SHA256 强制白名单
├── include/
│   └── tela_audio.h             # 唯一公开 C ABI 头文件（31 个 ta_* 函数、枚举、宏）
├── src/
│   ├── ta_internal.h            # TaContext、TaShortFifo / TaByteFifo、模块内部 vtable 与 magic 宏
│   ├── ta_util.c                # 句柄 magic 校验、ta_fail 线程局部错误串（__thread / __declspec(thread)）、FIFO 实现
│   ├── ta_api.c                 # 导出函数统一入口：参数校验、open 状态检查、按类型分发、ta_create/open/destroy、ta_encapsulate
│   ├── codecs/
│   │   ├── ta_opus.c            # libopus 编解码 / PLC / FEC / CTL
│   │   ├── ta_mp3.c             # LAME 编码（flush/ID3v2）+ minimp3 流式解码（l3_frame_bytes 完整帧对齐 + FIFO）
│   │   ├── ta_speex.c           # Speex NB/WB/UWB、预处理器联动、长度头与 SpeexHeader
│   │   ├── ta_speex_stub.c      # -DTA_WITH_SPEEX=OFF 时的占位实现
│   │   └── ta_wav.c             # WAV RIFF 44 字节头生成与 PCM 透传
│   ├── dsp/
│   │   └── ta_preprocess.c      # TA_CODEC_PREPROCESS：SpeexDSP 降噪/AGC/去混响/VAD，整帧缓冲 + out_fifo
│   └── resample/
│       └── ta_resampler.c       # libsoxr（SOXR_INT16_I + NO_DITHER）与 SpeexDSP 重采样，out_ready FIFO + flush
├── third_party/
│   └── minimp3.h                # vendored CC0 单头 MP3 解码器
└── tests/
    └── test_ta.c                # 原生 C 测试可执行文件 test_ta（CTest / 脚本直接运行）
```

符号与依赖隔离做法：

- 每个内部句柄首字段为 `uint32_t magic`（`TA_CODEC_MAGIC` 或 `TA_RESAMP_MAGIC`），`ta_ctx()` / `rs_handle()` 在每次 API 调用入口校验 magic，释放后置零/解引用前判空，从而把野指针或跨类型句柄误用挡在 wrapper 内，返回 `TA_ERR_INVALID_HANDLE`。
- 编译时开启 `-fvisibility=hidden`（GCC/Clang）；导出文件名由 `CMakeLists.txt` 从 `tela_audio.h` 正则提取 `ta_*` 函数名自动生成：
  - Windows：`tela_audio.def`（配合 `.dll` `PREFIX ""` 输出 `tela_audio.dll`）+ `-Wl,--exclude-libs,ALL`（MinGW）隐藏静态库符号；
  - Linux：`exports_linux.map`（`global: ta_*; local: *;`）版本脚本 + `--exclude-libs,ALL`；
  - macOS：`exports_macos.txt` 配合 `-exported_symbols_list`。
- 第三方库以 **静态库**（`STATIC`）构建并链接进唯一的 `tela_audio` 共享库；soxr 关闭 OpenMP 与 LSR、单线程运行规格 `soxr_runtime_spec(1)`，Speex 重采样符号加 `RANDOM_PREFIX=tela_sp` 前缀避免与外部库（如其他软件自带的 Speex）发生符号冲突。
- Windows 下 `tela_audio.dll` 不依赖任何第三方 DLL（不链 `opus.dll`/`mp3lame.dll` 等），只依赖系统库（`KERNEL32.dll`、`ADVAPI32.dll`、`msvcrt.dll`）。

完整的 C 函数、参数与错误码说明见 [native-codec-api.md](native-codec-api.md)。

---

## 流式抽象与事件模型

### `TelaEngine` 与生命周期

`core` 的 `TelaEngine extends AutoCloseable` 定义三个方法：`name()`、`isRunning()`、`close()`。所有引擎实现（包括 `codec` 里的编解码器与本地/云端适配器）统一 `try-with-resources` 管理资源：

- `close()` 必须**幂等**，关闭后 `isRunning()` 为 `false`；
- `codec` 原生包装类内部持有 JNA `Pointer handle` 与 `closed` 标记，关闭即调 `ta_destroy`（或 `ta_resampler_destroy`）并将指针置空，后续使用抛 `IllegalStateException` 或由 C 层返回句柄无效错误。

### 事件类型（`core.event`）

`TelaFatiEvent` 基类携带 `EventType type()`：

| `EventType` 枚举值 | 对应事件类 | 说明 |
| --- | --- | --- |
| `SPEECH_START` | `VadEvent`（`VadEvent.speechStart()`） | 语音活动起始窗口（用于即时打断/发 `speech_started` 协议事件） |
| `SPEECH_END` | `VadEvent`（`VadEvent.speechEnd()`） | 语音活动尾部结束 |
| `SPEECH_SEGMENT` | `VadEvent`（`VadEvent.segment(SpeechSegment)`） | 完整切出的一段话（`SpeechSegment(byte[] pcm, int sampleRate, long startMs, long endMs)`，PCM16 单声道） |
| `PARTIAL_TRANSCRIPT` | `TranscriptEvent`（`isPartial() == true`） | 流式 ASR 中间识别结果（实现 `TextEvent`） |
| `FINAL_TRANSCRIPT` | `TranscriptEvent`（`isPartial() == false`） | 流式 ASR 最终一句识别结果（实现 `TextEvent`） |
| `LLM_DELTA` | `LlmDeltaEvent` | LLM 流式文本增量（实现 `TextEvent`） |
| `LLM_DONE` | `LlmDoneEvent` | LLM 一轮生成结束（**注意**：`LlmDoneEvent` 是独立类，不实现 `TextEvent`，不会向分句器注入空文本） |
| `TOOL_CALL` | `ToolCallEvent` | 单次完整工具调用（`id`/`name`/`arguments`/`index`，流式参数聚合完成后发射一次；不实现 `TextEvent`） |
| `TTS_AUDIO` | 预留给 TTS 音频事件类型 | 当前 `StreamingTtsEngine` 流式接口直接发 `byte[]` 音频块 |
| `ERROR` | 预留给错误事件类型 | 引擎错误默认经 `Flow.Subscriber.onError(Throwable)` 下发 |

### 背压与 `Flow` 工具

- `FlowPublishers`：把 `List`/`Iterable`（`fromIterable`）、单值/多值（`of`）或已推送字节流适配为遵守 `request(n)` 需求的 `Flow.Publisher`，另提供透传订阅关系与下游需求的 `map(source, mapper)` 无状态元素映射工具；
- `FlowCollectors`：`collectList(publisher)`（阻塞收集到完成或抛异常）、`collectList(publisher, timeout)` 带超时收集，测试与小工具中常用；
- `ReframingSubscriber`（`codec` 包内部使用）：把任意上游 PCM 字节块重切成固定 `frameBytes` 的整帧交给 `OpusEncoder` / `SpeexEncoder`，流结束对末尾不足一帧的数据按编码器要求补齐静音后编码（保证流式上行不因分片大小不同而丢尾音）。这正是 `OpusEncoder.encode(publisher)` / `Mp3Encoder.encode(publisher)` 可以接收任意分块 `byte[]` 的原因。

---

## 语音流水线与全双工打断状态机

### 两层流水线

1. `TelaFatiPipeline`（文本 -> 语音）：
   `StreamingLlmEngine.chatStream(prompt, opts)` 发出的 `TextEvent` 增量进入 `SentenceSplitter`；每当凑出完整句子，立即提交该句 `StreamingTtsEngine.synthesizeStream` 合成，并把得到的音频块按序向下游发射。下游 `cancel()` 会同时取消当前 LLM 订阅和正在进行的 TTS 合成订阅，不继续排后续句子。
2. `VoicePipeline`（音频 -> 回复音频）：
   组合 `StreamingVadEngine` + `AsrEngine` + `TelaFatiPipeline`（可选 `ChatSession` 历史上下文）。提供两种模式：
   - 半双工 `listenAndRespond(micFrames, Consumer<String> onUserText)`：按 VAD 切出的 `SpeechSegment` 串行处理，适合有限 WAV 输入或演示。
   - 全双工 `listenAndRespond(micFrames, Callbacks)`：把 VAD 帧持续送入 VAD 流，另起专用工作线程执行 ASR、LLM 与 TTS，保证 VAD 输入线程不被长推理阻塞。

`Callbacks` 回调签名（全部允许传 `null`，内部做空值保护）：

| 回调方法 | 触发时机 |
| --- | --- |
| `onSpeechStart()` | VAD 检出语音开始（`SPEECH_START`） |
| `onBargeIn()` | 在已有回答正在进行时发生新的 `SPEECH_START`（用户插话打断） |
| `onSpeechEnd()` | VAD 检出一段语音结束 |
| `onUserText(String)` | 某段用户语音经 ASR 转写出非空文本 |
| `onResponseStart()` | 开始为一条新用户回复合成输出 |
| `onResponseEnd()` | 已开始回答的本条回复结束（正常完成、已开始回答后的出错或被打断均保证**严格一次**；失败时排在 `onTurnError` 之后调用） |
| `onTurnError(Throwable)` | 单回合 ASR/LLM/TTS 失败（含 60 秒回合超时）时触发，会话保持监听不终止流；ASR 未开始回答即失败时只触发本回调、不触发 `onResponseEnd` |

### 代际 token（generation）打断机制

全双工打断的核心难点是：当第 N 代 LLM/TTS 还没跑完、用户第 N+1 次说话时，旧的异步回调仍在陆续吐出音频块。`VoicePipeline` 采用**代际编号 + 会话状态对象**解决：

```mermaid
stateDiagram-v2
    [*] --> Idle: 等待语音输入
    Idle --> Listening: SPEECH_START / onSpeechStart
    Listening --> Listening: 持续送入 VAD 帧
    Listening --> Speaking: 段结束 → ASR 非空 → beginResponse(新 generation)
    Speaking --> Speaking: 当前 generation 的 TTS 音频块向下游 emit
    Speaking --> BargedIn: 新的 SPEECH_START（用户插话）
    BargedIn --> Listening: 递增 generation、取消旧 LLM/TTS 订阅、触发 onBargeIn + onResponseEnd(旧)
    Speaking --> Idle: 当前 generation 合成完成 → onResponseEnd(当前, 恰好一次)
    Idle --> Idle: 连接关闭 → 关闭上游与 TTS 订阅，取消剩余任务
```

- 每开始一条新回复生成递增的 `generation` 并新建会话对象；取消当前 LLM/TTS `Subscription`；旧任务即使稍后吐出 `onNext`，在入口检查所属 `generation != currentGeneration` 也会被直接丢弃，保证**过期音频绝不混进新回复**。
- `onResponseEnd` 通过会话锁内的 `responseStarted` 状态位与 `generation` 代际校验保证只回调一次（打断路径会先将 `responseStarted` 清 false 并递增 `generation`，旧任务稍后完成/出错不会重复回调）。
- `Callbacks` 在协议 Handler 中映射为具体协议消息（Realtime 的 `response.done(status=cancelled/completed)`、xiaozhi 的 `tts start`/`tts stop`/`stt` 等），详见 [voice-pipeline-and-protocols.md](voice-pipeline-and-protocols.md)。

---

## Spring Boot 装配模型

自动装配入口文件为 `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`，声明四个自动配置类：

| 自动配置类 | 开启条件（全部满足） | 主要 Bean |
| --- | --- | --- |
| `TelaFatiAutoConfiguration` | 类路径存在 Spring 上下文（由 starter 引入）；LLM/ASR/TTS 另带 `@ConditionalOnClass(name="...ProviderEngineFactory")` 保护 optional `local` | 默认 `StreamingVadEngine`（`adaptive` 或 `silero`）、`StreamingLlmEngine`（默认 `ollama` / `openai` / `providers` 注册名）、条件装配的 `StreamingTtsEngine`（`edge` / `tts.model-path` / `providers` 注册名）、条件装配的 `AsrEngine`（`asr.model-dir` / `providers` 注册名）、可选标点装饰、`EngineSessionGuard`、`EmotionResolver`、以及依赖齐备时的 `TelaFatiPipeline` 与 `VoicePipeline` |
| `RealtimeAutoConfiguration` | `tela.fati.realtime.enabled=true`、类路径有 `TextWebSocketHandler` 与 `local` 的 `PcmTtsEngine`（字符串 `name` 条件）、VAD/ASR/LLM/TTS 四个 Bean 全部存在 | 把 `RealtimeWebSocketHandler` 注册到 `/v1/realtime`（`WebSocketConfigurer`） |
| `XiaozhiAutoConfiguration` | `tela.fati.xiaozhi.enabled=true`、类路径有 `AbstractWebSocketHandler` 与 `local` 的 `PcmTtsEngine`、四个引擎 Bean 全部存在 | 把 `XiaozhiWebSocketHandler`（支持 v1/v2/v3 二进制帧）注册到 `/xiaozhi/v1/` |
| `XiaozhiMqttAutoConfiguration` | `tela.fati.xiaozhi.mqtt.enabled=true`（默认 false）、类路径存在 `mqtt` 的 `MqttServer` 与 `local` 的 `PcmTtsEngine`（字符串 `name` 条件）、四个引擎 Bean 全部存在 | 返回 `SmartLifecycle` 类型接口的 `xiaozhiMqttGateway` Bean（实例为 `XiaozhiMqttGateway`，内嵌 MQTT Broker 与 AES-128-CTR UDP 网关，与 WS 共享 `EngineSessionGuard`；与 WebSocket 端点开关互相独立） |

所有默认引擎 Bean 都带 `@ConditionalOnMissingBean(...)`——**用户在 `@Configuration` 中自定义的同名 SPI Bean 永远优先于自动装配**，方便替换为云服务（如自建 OpenAI 兼容 ASR/TTS 网关）或 mock。默认 `application.yml` 中 `spring.main.web-application-type: none`（示例模块为非 Web 命令行演示准备），启动 WebSocket 服务端时必须显式开启 servlet Web 环境（`--spring.main.web-application-type=servlet`），否则 Spring Boot 不会启动 Tomcat 监听端口。

### 多供应商 Map 注册表与云端引擎装配设计

- **`tela.fati.providers`（`Map<String, Map<String, Object>>`）**：外层键是用户自定义的供应商注册名，内层是松散参数 Map（`type` 指定协议类型或预设别名）。`llm.provider` / `asr.provider` / `tts.provider` 先精确（再忽略大小写）查注册表，命中则走 `ProviderSpec` + `ProviderEngineFactory`，未命中再走原有强类型分支，**100% 向后兼容**。
- **`ProviderSpec`（位于零依赖 `core.config`）**：预建归一化键索引（去除 `-`、`_`、`.` 并转小写），使 `base-url` / `baseUrl` / `base_url` 等价，解决 Spring 绑定内层松散 Map 键名不自动 relaxed 规范化的问题；同时提供 `getMap` 可修改拷贝与 `requireString` 中文报错校验。
- **`ProviderEngineFactory`（位于 `local`）**：集中维护 `type` 与预设别名白名单、预设默认 `base-url`/`model`/`extra-body`、启动期必填参数校验（API Key/模型/音色/凭据缺失抛中文 `IllegalArgumentException`），并对未知配置键默认输出 `WARNING`（只打印键名，绝不打印密钥值）或按 `strict-keys: true` 拒绝启动。
- **`ProviderBeanConditions`（自定义 `Condition` + Spring `Binder`）**：ASR / TTS 统一收敛为单个 `@Bean` 方法，用 `AsrCondition` / `TtsCondition` 在条件阶段判断是否需要创建 Bean（命中注册表或满足传统路径条件才匹配），**绝不通过返回 `null` 产生 `NullBean`**；方法签名只使用 SPI 类型与 `ConfigurableListableBeanFactory`（不引入 `local` 类型参数），`local` 类只在方法体内引用，配合 `@ConditionalOnClass(name = "...")` 保证 `local` 模块缺席时类链接安全。
- **云端/WS 客户端协议底座**：`SseEventReader`（W3C SSE 帧解析）、`StreamingHttpSupport`（URL 版本段补全、WS scheme 转换、multipart 组装、`Pcm16Aligner` PCM 偶数对齐、`PushSubscription` 一次性终止与取消关流）、`WsClientSupport`（JDK `WebSocket` 封装，自动 `request(1)` 窗口维护、分片文本拼帧、鉴权/Workspace 头与事件封装）。所有 HTTP SSE 与 WebSocket 引擎的 `cancel()` 均会立即关闭底层输入流或 `ws.abort()`。详见 [providers-and-models.md](providers-and-models.md)。

---

## 关键设计取舍

本节记录几个容易被后来者质疑或“顺手改掉”的核心架构决策及其原因。若未来推翻其中某项，请同步修改本节与 [CLAUDE.md](../CLAUDE.md)。

### 为什么用 JNA Direct Mapping，而不是 JNI 或 Java 22+ FFM API？

- **对比 JNI（C 侧写 `JNIEXPORT Java_...`）**：JNI 需要为每个方法手写 `FindClass`/`GetMethodID`/数组临界区拷贝代码，把 Java 类全限定名硬编码进 C 代码，维护成本高且和 JVM 强耦合。本项目的 C wrapper 保持**纯 C99 不依赖任何 JDK/JNI 头文件**，因此既能给 Java 用，也能被 Python `ctypes`、Rust FFI、Go cgo 或 C# P/Invoke 直接复用——C 库是完全独立、可独立测试的产物。
- **对比 JEP 454 标准 FFM API（`java.lang.foreign`，JDK 22 正式化）**：本仓库编译基线定为 **Java 21 LTS**（`maven.compiler.release=21`），而 Java 21 中的 FFM 仍是预览特性，需要 `--enable-preview` 给所有下游用户带来巨大麻烦。JNA 5.19.1 的 **Direct Mapping**（`Native.register(TelaAudioLibrary.class, lib)`）是纯运行期能力，不需要预览开关，性能又远好于传统 JNA Interface Mapping（避免了动态代理反射开销，接近 JNI）。
- **代价与约束**：Direct Mapping 要求 Java 方法名与动态库导出符号名严格一致（`ta_*` 下划线命名），所以 `TelaAudioLibrary` 在 Checkstyle 中单独豁免了 `MethodName`/`ParameterName`（见 `suppressions.xml`）。这是一个刻意保留的、边界清晰的 FFI 例外，而不是命名规范松懈。

### 为什么自己包一层 `tela_audio` C wrapper，而不直接用 JNA 绑 `libopus` / `libmp3lame` / `libsoxr`？

1. **统一句柄与参数模型**：原生各库 API 风格截然不同——Opus 是指针句柄 + 变参 `opus_encoder_ctl`（JNA 调 C 变参函数在跨平台上非常容易踩 ABI 坑！），Speex 也是变参 `speex_encoder_ctl`，LAME 是 `lame_t` 加大量 `lame_set_*` 和编码缓冲语义，soxr 有自己的 `soxr_t` 与 recipe 位掩码。变参函数在 JNA 上要么传 `Object...` 承担类型提升不匹配风险，要么写多个精确签名重载。把这些差异全部收敛到 C 编译器内部的 `ta_set_int(param_id, value)` 分发中，**JNA 侧只有固定原型 C 函数**，跨 Windows/MinGW/MSVC/Linux/macOS 的 ABI 风险降到接近零。
2. **静态链接与符号隔离**：如果只绑系统 `libopus.so`，用户机器没装对应版本就起不来，不同 Linux 发行版 glibc/soname 版本碎片化严重。把第三方库编译为静态库链进唯一的 `tela_audio` 共享库并**隐藏所有非 `ta_*` 符号**，让最终 Java 用户拿到一个自包含 DLL/SO/Dylib，不挑宿主系统装没装编解码包，也不会和宿主进程已加载的另一个 `libopus` 冲突。
3. **在 C 层解决流式状态与内存生命周期**：minimp3 小块输入丢帧问题、LAME 编码器 `flush` 幂等与 EOF 状态机、预处理一帧延迟缓冲、soxr 尾部排空——放在 C 层用确定性的 FIFO 和句柄 magic 管理，比跨 JNA 边界在 Java 里维护原始字节偏移安全得多，C 层还可脱离 JVM 用 `test_ta` 直接跑测试。
4. **包体积与性能**：C wrapper 只做参数校验与薄转发，编解码热循环全在 C 内部完成，Java 与 C 边界每次只跨一次（传 `short[]` / `byte[]` 整帧或流块），不逐样本跨界拷贝。

### 为什么 PCM 参数统一用 int16 采样值个数，而 Java 接口多用 `byte[]`？

- C 层用 `int16_t*` 指针与 `in_samples`（采样值个数，= 帧数 × 声道数）与 C 标准音频库（libopus 的 `int16_t pcm[]` + `frame_size` 每声道帧数、minimp3 的 `short*`、LAME 的 `short*`）天然同构，不需要在 C 里到处 `/ 2` 把字节换算回采样导致奇数字节换算 bug。
- Java 上层（尤其是 WebSocket/RTP 网络包、WAV `data` chunk、MP3 解码流）天然流通的是**小端字节数组 `byte[]`**，用 `byte[]` 作为 Java 公开接口的主类型避免了网络/文件字节流和 `short[]` 之间来回显式拷贝的心智负担。`Pcm16` 提供 `byte[]` ↔ `short[]` 转换，而 JNA 边界上传给 C 的是 `short[]`（JNA 原生映射 `int16_t*` 零手动编解码）——`OpusEncoder`/`Mp3Encoder`/`PcmPreprocessor` 在包装层一次性转换好。

### 为什么流式 API 统一用 JDK `Flow.Publisher` 而不是 Reactor `Flux` 或 RxJava？

- `java.util.concurrent.Flow` 自 Java 9 起就在 JDK 标准库里。SPI 模块（`core`/`vad`/`asr`/`llm`/`tts`）如果返回 `Flux`，会把所有只想做简单桌面工具或嵌入式语音盒子的下游用户强行绑上 Reactor Netty 生态（几 MB 依赖与特定线程调度模型）。
- 使用 `Flow.Publisher` 时：用户有 Spring WebFlux/Reactor 环境可以直接用 `Flux.from(publisher)` 桥接；没有的话用项目自带的 `FlowPublishers` / `FlowCollectors` 就能订阅、收集和超时控制。项目内需要的只是“推送分片 + 响应 `request(n)` 背压 + `cancel()` 取消”这一最小契约，标准接口已经完全够用。

### 为什么协议 JSON 自己写 `Json`，Spring Boot 明明带了 Jackson？

- Spring Boot 4 的 JSON 栈切到了 **Jackson 3**（包名从 `com.fasterxml.jackson` 迁到 `tools.jackson`），如果协议代码直接 import Jackson 2 的 API 会在 Spring Boot 4 启动期炸掉，且 `core`/`local` 模块一旦依赖 Jackson 就违背了“零第三方运行时依赖”原则。
- Realtime 和 xiaozhi 的协议报文都很浅（2~4 层 JSON 对象/数组，少量字符串、整数、布尔、base64 字符串）。自研一个约几百行、带完备单元测试的递归下降 JSON 解析器与 `Json.stringify`（`core.json.Json`），不仅零外部依赖、能在任何 JDK 程序里独立跑协议编解码单测，还能做到对畸形 JSON 返回 `null` 由 `tryParseObject` 宽容处理（协议层要求未知/损坏报文不断连，抛 Jackson `JsonParseException` 反而会绕过业务容错）。这也是 EdgeTTS 文本解析、OpenAI SSE 行内 `data:` 解析共用的同一套工具。

### 为什么把“唤醒门控”“情绪推断”“会话并发上限”放在 starter 编排层，而不是塞进 ASR/LLM 引擎里？

引擎 SPI 的职责是单一能力（把语音转成文字、把文本生成文字、把文字读出来）。**什么时候该听（唤醒词门控）、说话前带多少轮上下文（`ChatSession` 截断）、一句话怎么分句送 TTS、被打断时旧音频怎么丢弃（`VoicePipeline`）、同时允许多少个连接占用推理资源（`EngineSessionGuard`）**——这些都是“会话/产品策略”，不是“声学或模型能力”。放在 starter 编排层后，换底层 ASR 模型（比如把 sherpa 换成 Whisper 云服务）不需要改动任何打断/门控代码，反过来换交互协议（从 Realtime 换到 Xiaozhi）也能复用同一套 `VoicePipeline` 与 `ChatSession`。
