# 更新日志（CHANGELOG）

本项目遵循 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/) 的记录风格，版本号遵循语义化版本（SemVer）。

## [Unreleased]

## [1.0.0-rc1] - 2026-12-24

首个预发布候选。在既有自研内核之上完成稳定化：首次使用与首次 CI 会碰到的问题、跨平台构建，以及发布产物中的许可证文本。同时纳入可取消 ASR、长连接流式会话与 RAG 检索底座。

### 修复（Fixed）

- `InMemoryVectorStore.addAll` 在空库批量写入时未推进维度，混维记录可全部入库；现先校验本批次维度，失败不留下半成品。
- `KeywordIndex.add` / `addAll` 对同一文档 ID 只追加不覆盖，热更新会重复命中；现按 ID 覆盖。
- `HybridKnowledgeBase.ingest` 重复写入同一文档会让关键词路膨胀、文档变短后残留旧切块；现按文档 ID 替换旧切块，Embedding 失败时保留旧索引。
- Windows PowerShell 5.1 下 `scripts/build-native.ps1` 与 `scripts/install-sherpa-onnx.ps1` 因无 BOM 的 UTF-8 中文注释无法解析。
- 手动 `response.create` 回复超时原逻辑先走 `cancelActiveResponse` 发 `cancelled` 导致后续 `failed` 无法发送；现回 `error`（`response_timeout`）并结算唯一的 `response.done(status="failed")`；自动回合 LLM/TTS 失败同样保证发出 `failed` 而不是误报 `completed`。
- `AnthropicLlmEngine` `prompt=null` 在 `messages` 过滤后为空（全 system 或空文本）时立即报 `IllegalArgumentException`。
- `IdleTimeoutInputStream` 区分主动 `close()` 与空闲超时（主动关闭不误报为超时），EOF 后不再重复排超时任务。
- OpenAI Realtime 超过 Tomcat 默认 8KB 的文本消息以 1009 断开；现支持分片累积，缓冲上限 15MB。
- `VoicePipeline` 单回合 ASR/LLM/TTS 失败会取消 VAD 订阅，会话随后不再响应语音；现仅结束当前回合。
- `AnthropicLlmEngine` 在 `prompt=null` 且 `messages` 非空时不再空指针。
- Linux 编译缺少 `stddef.h`、`test_ta` 未链接 libm；macOS 构建脚本在 bash 3.2 下展开空数组失败；发布工作流改用仍可用的 macOS runner，并在汇总任务中先编译原生库。
- Linux 编译 Speex / SpeexDSP 时找不到 CMake 生成的 `speex_config_types.h` / `speexdsp_config_types.h`；现将 `_deps/gen/include/speex` 加入对应静态库的 include 路径。
- MQTT 持久会话在连接已关闭但尚未 `detach` 的窗口内，不再把离线 QoS 0 消息误入离线队列，避免重连后把本应丢弃的消息排到后续投递前面。

### 变更（Changed）

- `SherpaVadEngine` 改为每次订阅创建独立 `Vad`，避免多会话互相占用与串音；多路并发会话的 native `Vad` 释放与音频写入/关闭按各订阅锁互斥（防止释放后仍被读写导致崩溃）。
- LLM HTTP 流增加 60 秒空闲超时；语音回合与 Realtime 手动回复增加 60 秒总超时。
- Realtime / xiaozhi 手动模式音频缓冲上限 60 秒；xiaozhi MQTT+UDP 语音会话空闲 5 分钟回收。
- `NativeAudio` JAR 解压缓存目录加入原生库内容哈希。
- MQTT 匿名监听非回环地址时打印 WARN。
- Maven 版本改为 `1.0.0-rc1`；JAR、原生 zip 与 Release 附件附带 LICENSE、NOTICE 与第三方许可证全文，Release 另附 LGPL 对应源码归档（`1.0.0-rc1` 发布附件全为普通文件，可直接 `sha256sum` 与上传）。
- 发布文档中的 macOS runner 改为 `macos-15-intel` / `macos-15`；日常 CI 临时允许 `rewrite` 分支触发。
- `StreamingTtsEngine` Javadoc 明确 `synthesizeStream` 块粒度与首块延迟取决于底层模型（HTTP chunked 不等于模型流式）及 `Subscription.cancel()` 应尽快中止上游读取的契约（仅注释澄清，不改签名与正常路径行为）。
- `StreamingHttpSupport.openCheckedStream` 改为 `sendAsync` 并在等待前绑定取消 closer，取消时同时取消在途请求与 `IdleTimeoutInputStream` 看门狗定时器（修复 HTTP TTS/流式调用在等响应头阶段 `cancel()` 不中止底层连接、以及看门狗定时器残留）；`QwenRealtimeTtsEngine`、`CosyVoiceWsTtsEngine` 的 `ws.abort()` closer 提前到建连前绑定。既有 `transcribe` 与 `synthesizeStream` 默认行为均不改变。

### 已知限制（rc1）

- 云端 ASR/LLM/TTS 供应商仅经过本地 mock 测试，未对真实厂商接口做自动化验收。
- xiaozhi：无 OTA HTTP 端点、无设备 MCP、不下发 `tts sentence_start` 字幕、无系统提示词配置项。
- OpenAI Realtime：下行事件不是完整 GA 序列；不支持 `conversation.item.truncate` 与浏览器子协议鉴权；默认 VAD 通道与手动/工具通道的对话历史尚未合并。
- 尚未发布到 Maven Central。

### 新增（Added）

- **MQTT 持久会话与在途消息重试（`tela-fati-mqtt`）**：`MqttBrokerConfig` 新增 `maxOfflineMessages`（默认 1024）、`retryIntervalMillis`（默认 5000）、`maxRetryIntervalMillis`（默认 60000）、`maxRetryAttempts`（默认 5，0 不限）、`sessionExpiryMillis`（默认 0 永不过期）及 `withMaxOfflineMessages`/`withRetryPolicy`/`withSessionExpiryMillis`（旧 6 参构造器保持兼容）；`MqttServer` 支持 `cleanSession=false` 内存持久会话：断连保留订阅/在途 QoS 1/2/入站 QoS 2 状态与有界离线队列，重连回 `sessionPresent=true` 并按原 packetId 重发 `PUBLISH`（`DUP=1`）/`PUBREL`，连接内按指数退避周期重传并受最大次数约束，支持离线会话过期清理；`MqttClient` 新增 `sessionPresent()` 与 `withCleanSession(boolean)`，重连会话恢复时跳过重复订阅并重发在途消息、客户端入站 QoS 2 去重；同步更新 `docs/mqtt-and-xiaozhi-transports.md`（明确状态仅内存、Broker 重启即丢失）。
- **新增模块 `tela-fati-mqtt`（纯 JDK MQTT 3.1.1，零第三方运行时依赖）**：自研 MQTT 3.1.1（level 4）线报文编解码 `MqttPacketCodec`（严格校验 flags/QoS/UTF-8/packetId、1~4 字节 Remaining Length、流式半包粘包处理，非 level 4 回 `CONNACK` code 1）、`MqttTopics` 规范通配匹配；内嵌 Broker `MqttServer`（虚拟线程、单连接写锁、`MqttAuthenticator` 扩展、同 clientId 原子接管与身份安全清理、`SUBACK`/`UNSUBACK` 等长保序、投递 QoS 取 min 与每连接独立 packetId、QoS 0/1/2 确认状态机、KeepAlive 1.5 倍超时、遗嘱 Will、`MqttSession.publish` 直发能力）与 `MqttClient`（QoS 0/1/2、唯一 packetId 关联 ACK、心跳、可选 TLS `SSLSocketFactory` 与可选指数退避自动重连，密码脱敏）。分层思想参考作者自有项目 JavIoT Nexus（`iot-nexus`），网络与编解码为纯 JDK 重写并修正旧实现多处 MQTT 3.1.1 细节缺陷。
- **xiaozhi-esp32 多传输支持**：
  - `/xiaozhi/v1/` 支持 **v1/v2/v3** 二进制帧（新增 `XiaozhiBinaryCodec`）：按 `hello.version`（显式键）/ `Protocol-Version` 握手头协商，v2 16B 大端头与 v3 4B 头编解码，兼容前 8 字节全 0 的官方网关 v2 帧，`type=1` 二进制 JSON 帧解析，畸形帧宽容忽略不断连；支持 `goodbye` 关闭会话；语音状态机抽取为传输无关 `XiaozhiSession` 供 WS 与 MQTT 复用。
  - 新增可选 **MQTT + UDP 传输桥**（`XiaozhiMqttAutoConfiguration` / `XiaozhiMqttGateway` / `XiaozhiUdpCodec`）：`tela.fati.xiaozhi.mqtt.enabled=true`（默认 false，独立于 WS 开关）时启动内嵌 MQTT Broker 与 UDP 端口，按官方 16B 头 AES-128-CTR（每包 IV=包头）与 `ssrc` 路由收发加密 Opus 音频，MQTT 控制 JSON 直发设备 `replyTopic`；支持静态凭据常量时间校验（`tela.fati.xiaozhi.mqtt.username/password`）或自定义 `MqttAuthenticator` Bean；`goodbye` 防乒乓不回包、TCP 断开自动清理；与 WS/Realtime 共享 `EngineSessionGuard`。optional `mqtt` 缺席时 `@ConditionalOnClass(name=...)` 与 `SmartLifecycle` 返回接口保证类加载安全。
- **OpenAI Realtime 协议增强**：新增 `input_audio_buffer.commit`/`input_audio_buffer.clear`（回 `committed`/`cleared`）、`response.create`（主动回复，支持 `response.instructions/tools/tool_choice/input` 单次覆盖）、`conversation.item.create`（`message`/`function_call_output` 等，回 `conversation.item.added` 与 `done`）、`session.update` `turn_detection` GA（`audio.input.turn_detection`）与 beta 双路径切换（显式 `null` 手动模式 / `server_vad` 自动 VAD）及 `tools`/`tool_choice`；`response.cancel` 真实取消进行中 LLM/TTS 并保证每次回答 `response.done` 严格一次。默认 `server_vad` 自动行为完全不变。
- **LLM 工具调用与多模态透传（`OpenAiLlmEngine` + `core`）**：新增 `EventType.TOOL_CALL` 与 `ToolCallEvent`（不实现 `TextEvent`）；`OpenAiLlmEngine` 支持 `options.tools`/`tool_choice` 顶层透传（受 `mergeExtraOption` 保护不被 `extraBody` 覆盖）、聚合流式 `delta.tool_calls` 在 `LlmDoneEvent` 前按 index 发出完整 `ToolCallEvent`（`finishReason` 透传 `tool_calls`）、`options.images` 多模态图片组装（URL / data URI / 本地路径 / byte[]）、多模态历史与 `role:"tool"`/`tool_calls` 透传，以及 `prompt=null` 纯 `messages` 续轮。`TelaFatiPipeline` 新增 `speakEvents` 复用分句合成并透传非文本事件，`ChatSession` 新增带 `extraOptions` 的 `chatStream` 重载。
- **Native 全平台分发产物与 CI 6 平台原生构建**：`tela-fati-codec/pom.xml` 新增默认关闭的 `-Pnative-classifiers` profile（隔离 staging 目录，不影响默认仅含当前平台的主 jar），配合 `scripts/package-native-classifiers.sh` 一键产出并 `jar tf` 自检 6 个平台 classifier 完整 codec jar 与 `all` uber-native jar（可用 `--install` 装入本地仓库按 `<classifier>` 坐标引用，`NativeAudio` 零改动）；`release.yml` 扩展为 6 个原生架构 runner（含 `ubuntu-24.04-arm`、`windows-11-arm` MSVC `-Arch ARM64`）原生编译运行 `test_ta`，发布前做隔离 JVM 真实 native 加载与 fat jar 运行冒烟。
- 新增主题页 [docs/mqtt-and-xiaozhi-transports.md](docs/mqtt-and-xiaozhi-transports.md) 并同步全部文档导航与规范。
- 新模块 `tela-fati-rag`（零第三方运行时依赖，仅依赖 `core`）：`EmbeddingEngine` / `VectorStore` / `Reranker` / `KnowledgeBase` SPI 与纯 Java 实现 `TextChunker`（复用 `SentenceSplitter` 切块 + overlap）、`KeywordIndex`（中文 bigram + 英文词 TF-IDF + 短语加权）、`InMemoryVectorStore`（余弦相似度，维度校验）、`HybridKnowledgeBase`（向量 + 关键词 weighted/RRF 融合、单路自动降级、可选 `Reranker`）、`WeightedReranker`、`HybridOptions`。
- `tela-fati-local` 新增 HTTP Embedding 引擎：`OpenAiEmbeddingEngine`（OpenAI 兼容 `/v1/embeddings`，支持 `dimensions` 与批量、空文本不发请求、仅支持 float 数组并报可读错）、`OllamaEmbeddingEngine`（原生 `/api/embed`）；`ProviderEngineFactory` 新增 `EMBEDDING_ALIASES`、`embeddingTypes()` 与 `createEmbedding(ProviderSpec)`，预设覆盖 `openai-embedding`、`ollama-embedding`（`ollama-embed`）、`dashscope-embedding`（`qwen-embedding`/`aliyun-embedding`）、`volcengine-embedding`（`ark-embedding`/`doubao-embedding`）、`hunyuan-embedding`（`tencent-embedding`）。
- 新增 `docs/rag-and-embeddings.md` 并同步 `README.md` / `docs/README.md` 导航、`docs/architecture.md` 模块表与 Mermaid（模块数 11→12）、`docs/providers-and-models.md` Embedding 章节、`CLAUDE.md` 与 `tela-fati-bom`。未加 Spring Boot starter 自动装配，不改变现有 LLM/ASR/TTS/协议默认行为。
- `AsrEngine` 向后兼容新增 `default transcribe(SpeechSegment, Duration timeout, BooleanSupplier cancelled)`（默认委托旧 `transcribe(segment)`）；`OpenAiAsrEngine` 与 `DashScopeAsrEngine` 覆写为 `sendAsync` 异步请求，超时或 `cancelled=true` 时取消在途 exchange 立即中止底层 HTTP 连接并释放响应流，错误信息不泄露 `api-key`/`Authorization`。
- 新增 `io.github.lincanyitse.telafati.asr.StreamingAsrSession` 长连接多轮流式会话接口（`push` / `endSegment` / `pushSegment` / `isOpen` / 幂等 `close`），并在 `AsrEngine` 新增 `default supportsStreamingSession()`（默认 `false`）与 `default openStreamingSession(...)`。`ParaformerWsAsrEngine`（串行多任务新 `task_id` 复用同一 WS）与 `QwenRealtimeAsrEngine`（同 session 多次 `commit` 复用同一 WS）已实现，跨句复用连接避免重复建连握手。

- **多供应商 Map 注册表 `tela.fati.providers`**：在 `tela.fati.providers.<name>` 用松散参数 Map（`type` 或 `preset` 指定协议类型/预设别名）声明任意多个供应商，再把 `tela.fati.llm.provider` / `asr.provider` / `tts.provider` 填成该注册名即可自动装配，新增供应商无需改动 `TelaFatiProperties` 字段；原有 `ollama`/`openai`/`edge`/`local`/`streaming`/`offline` 强类型配置 100% 向后兼容。
  - 新增 `core` 零依赖工具 `ProviderSpec`：键名忽略 `-`、`_`、`.` 与大小写归一化（`base-url`/`baseUrl`/`base_url` 等价），支持 `getInt`/`getDouble`/`getBoolean`/`getMap` 与 `requireString` 中文报错。
  - 新增 `local` 统一工厂 `ProviderEngineFactory`：集中管理 `type` 与预设别名、默认 `base-url`/`model`/`extra-body`（用户配置优先，`extra-body` 中设 `null` 可移除预设默认键），启动期中文必填校验，未知键默认 `WARNING`（只打键名不打值）或 `strict-keys: true` 拒绝启动。
  - starter 装配改为统一 `@Bean` 方法 + 自定义条件 `ProviderBeanConditions`（基于 Spring `Binder` 读 `Environment`）：命中注册表时无需配置 `model-dir`/`model-path` 即装配云端 ASR/TTS，条件不满足时不创建 Bean，参数有误抛中文异常而**绝不返回 null Bean**；所有引擎 Bean 保持 `@ConditionalOnMissingBean` 与用户自定义 Bean 优先。
  - 新增 `META-INF/additional-spring-configuration-metadata.json`（补充 `providers` 说明与 `provider` 值 hints）并由 `ConfigurationMetadataTest` 校验合并结果。
- **LLM 扩展**（纯 JDK `HttpClient` + 自研 `Json`，零厂商 SDK）：
  - `OpenAiLlmEngine` 向后兼容增强：`defaultExtraBody` 与单次 `options.extraBody` 合并（保护 `messages`/`stream`），支持关闭推理模型的思考参数；默认忽略 `delta.reasoning_content` 保证语音低延迟，可选 `includeReasoning` 开启输出；`close()` 幂等中止活跃流。
  - 预设别名：`openai`、`deepseek`、`qwen`（默认带 `enable_thinking:false`）、`moonshot`/`kimi`、`zhipu`/`glm`（默认关 `thinking`）、`volcengine-ark`/`ark`（校验接入点 `model` 必填）、`siliconflow`、`groq`、`gemini`、`ollama`、`vllm`、纯协议 `openai-llm`（智能 URL 补全兼容 `/v4`、`/v3`、`/v1beta/openai` 等非 `/v1` 版本前缀）。
  - 新增 `AnthropicLlmEngine`（`type: anthropic` / `claude`，默认 `claude-haiku-5-5`）：Claude 原生 `/v1/messages` SSE，`x-api-key` + `anthropic-version: 2023-06-01`，`system` 提取合并到顶层、`messages` 仅含 `user`/`assistant`；解析 `content_block_delta` 的 `text_delta` 发增量、`message_delta` 记录 `stop_reason`、`message_stop` 发一次 `LlmDoneEvent`，`error` 事件与非 200 报错且不泄露 Key。
- **云端 ASR 扩展**：
  - `OpenAiAsrEngine`（`openai-asr` / `groq-asr` / `siliconflow-asr`）：multipart `/v1/audio/transcriptions` 用 `WavFile.toBytes` 内存打包 WAV 上传，支持 `language`/`prompt`。
  - `DashScopeAsrEngine`（`dashscope-asr`，`StreamingAsrEngine`）：百炼 `qwen3-asr-flash` OpenAI 兼容 `input_audio` Base64 WAV Data URI 直传（无需公网 OSS URL），顶层 `asr_options`（`language`、`enable_itn`），非流式与 SSE `delta.content` 流式返回均支持，10MB 上限防御。
  - **千问 WebSocket 实时 ASR `QwenRealtimeAsrEngine`**（`dashscope-realtime-asr` / `qwen-asr-realtime`）：用 JDK 内置 `HttpClient.newWebSocketBuilder()` 自研实现 `/api-ws/v1/realtime` 协议，`session.update`/`session.updated` 握手、`input_audio_buffer.append` 分片 Base64 上行（自动经 libsoxr 重采样到 `sample-rate`）、支持 `manual`（外部 VAD 切句发 `commit`）与 `server_vad`（`turn_detection` 服务端切句）两种模式，`text+stash` 映射 partial、`transcript` 映射 final、`session.finish`/`session.finished` 结束握手；支持 `corpus` 上下文热词、`language`、`workspace-id`。
  - **Paraformer 双工 WebSocket ASR `ParaformerWsAsrEngine`**（`dashscope-ws-asr` / `paraformer-ws-asr`）：`/api-ws/v1/inference`（`run-task` 携带必填 `payload.input:{}`、**二进制帧 PCM16 上行**、`finish-task` → `task-finished`），`sentence_end` 映射 final/partial，支持 `language_hints` 与 `extra-parameters` 透传及可选 `realtime-pacing` 节流。
- **云端 TTS 扩展**（全部实现 `StreamingTtsEngine`，可直接经 `PcmTtsEngine` 驱动 Realtime 与 Xiaozhi 协议端点）：
  - `OpenAiTtsEngine`（`openai-tts` / `siliconflow-tts`）：`/v1/audio/speech` 支持 `response_format=mp3`（默认）或 `pcm`（24kHz 裸 PCM16）、`instructions` 语气指令、`speed` 与 `extra-body`，`InputStream` 边收边发，`cancel()` 立即关流。
  - `DashScopeTtsEngine`（`dashscope-tts`）：百炼 HTTP SSE（`X-DashScope-SSE: enable`），`qwen3-tts*` 走 `multimodal-generation/generation`（24kHz 裸 PCM16），`cosyvoice*`/`qwen-audio*` 走 `SpeechSynthesizer`（`input.format=pcm`、可配 `sample_rate`），统一输出 `pcm16` 并忽略尾帧 `audio.url` 不重复下载。
  - **千问 WebSocket 实时 TTS `QwenRealtimeTtsEngine`**（`dashscope-realtime-tts` / `qwen-tts-realtime`）：用 JDK `WebSocket` 自研实现 `qwen3-tts-flash-realtime`（含 instruct 模型）Realtime 协议，`session.update` 后等待 `session.updated`，链式保序发送 `input_text_buffer.append`/`commit`/`session.finish`，逐帧解码 `response.audio.delta`（24kHz PCM16 裸流）实时下发，`session.finished` 完成；支持 `voice`、`language_type`、`speech_rate`、`pitch_rate`、`volume`、`instructions` 与 `extra-session`。
  - **CosyVoice 双工 WebSocket TTS `CosyVoiceWsTtsEngine`**（`dashscope-ws-tts` / `cosyvoice-ws-tts`）：`/api-ws/v1/inference` `SpeechSynthesizer` 双工任务，收 `task-started` 后链式发 `continue-task`+`finish-task`，通过 **WebSocket 二进制帧**流式接收音频（默认裸 PCM16 可配 `mp3`），支持 `volume`/`rate`/`pitch`/`enable-ssml`/`extra-parameters` 与 `task-failed` 错误透传。
  - `VolcengineTtsEngine`（`volcengine-tts` / `doubao-tts`）：火山豆包 TTS V3 单向 HTTP SSE，支持 `X-Api-Key` 与 `X-Api-App-Id`+`X-Api-Access-Key` 双鉴权、`X-Api-Resource-Id`（默认 `seed-tts-2.0`）与 `voice_instruction`/`emotion`/`speed_ratio`；按官方事件码处理 `352` 音频、`351` 字幕忽略、`152`/`20000000` 正常结束、`153`/非零码报错。
- **离线标点恢复后处理**：新增 `PunctuationRestorer`（函数式接口）、`SherpaPunctuationRestorer`（基于本地 sherpa jar 2.0.3 的 CT-Transformer `OfflinePunctuation`）与装饰器 `PunctuatingAsrEngine`；通过 `tela.fati.punctuation.enabled=true` + `model-path`（或自定义 `PunctuationRestorer` Bean）自动包装装配的 ASR 完整句结果。
- **演示与文档**：`examples` 的 LLM / ASR / TTS 演示参数支持直接填 `providers` 注册名；示例 `application.yml` 增加多供应商注释模板；新增 [docs/providers-and-models.md](docs/providers-and-models.md) 并接入 README 与文档中心双导航及同步矩阵。
- **离线自动化测试扩展**：新增纯 JDK `ServerSocket` RFC 6455 迷你 WebSocket 服务端测试桩（`MiniWsServer`）与本地 `HttpServer` mock，对全部 HTTP 与 WebSocket 新引擎做零外网、零模型自动化测试（含 PCM 逐字节还原、跨块奇数字节对齐、取消即停、401/错误事件、不泄露 Key 断言与 MP3 解码 DFT 频谱主峰校验）。

### 变更（Changed）

- `scripts/build-native.ps1` 新增 `-Arch` 参数（透传 CMake `-A`）；`native/CMakeLists.txt` 中 `test_ta` 的 `-Wl,--exclude-libs,ALL` 链接选项限定为 `if(MINGW)`（修复 MSVC 构建兼容性，C ABI 未变）。
- GitHub Releases 中的示例 fat jar 改为包含全 6 平台自研 `tela_audio` 的 `tela-fati-examples-<tag>-all.jar`（替代原先仅含 linux-x86_64 的 `-linux-x86_64.jar` 命名；内部 sherpa native 仍为构建平台版本）。日常 `build.yml` 仍为 3 平台矩阵不变。
- `OpenAiLlmEngine` 的 `LlmDoneEvent.finishReason()` 透传服务端 `finish_reason`（普通文本轮仍为 `stop`，工具轮为 `tool_calls`）；`Realtime` 的 `session.update` `voice` 在手动/工具语音回复路径下作为 TTS `voice` 选项透传。

## [1.0.0-SNAPSHOT] - 2026-12-23

自研重写首个可运行里程碑：不依赖 `opus-java-natives` / `jlayer`，由自研 C wrapper 与 JNA Direct Mapping 提供原生音频底座。

### 新增（Added）

- **自研 C wrapper `tela_audio`（`native/`）**：C99 ABI（31 个 `ta_*` 导出函数，版本宏 `TA_ABI_VERSION 0x00010000`），静态链接并隐藏第三方符号：
  - libopus 1.5.2：Opus 编解码、PLC（丢包隐藏）、FEC（带内纠错）、VBR/复杂度/application/signal 参数、lookahead 查询、状态 reset；
  - libmp3lame 3.100 + 内置 minimp3（CC0）：LAME MP3 编码（CBR/VBR、输出采样率转换、ID3v2 标签生成、尾帧 flush）与 minimp3 任意分块流式解码（自研帧边界对齐，杜绝小块喂入丢帧）；
  - Speex + SpeexDSP 1.2.1：NB/WB/UWB 编解码、quality/VBR/ABR、可选 1 字节长度头、SpeexHeader 头包读取；SpeexDSP 预处理（降噪 / AGC / 去混响 / VAD，内部整帧对齐缓冲）；
  - libsoxr 0.1.3 与 SpeexDSP 双后端重采样器：`auto` / `soxr` / `speexdsp` 后端切换、质量等级、`flush` 尾部排空与 `reset`；
  - WAV RIFF 头生成与封装辅助接口；
  - 供应链与构建规范：依赖版本统一由根目录 `deps.env` 驱动，归档强制 SHA256 白名单（`native/cmake/deps.sha256`）校验；自有 C 源码在 `-Wall -Wextra -Werror`（MSVC `/W4 /WX`）下零告警编译；仅导出 `ta_*` 符号，Windows DLL 仅依赖系统库（`KERNEL32` 等）；`native/tests/test_ta.c` 覆盖全链路断言（含 MP3 440Hz DFT 主峰校验）。
- **Maven 11 模块（Java 21 基线、Spring Boot 4.1.3）**：
  - `tela-fati-bom`：统一依赖坐标（含 sherpa-onnx 各平台 native jar 坐标与 JNA）；
  - `tela-fati-core`：`TelaEngine` 生命周期接口、`EventType`/`TelaFatiEvent` 事件族、`Pcm16`/`PcmFrames`/`SpeechSegment`/`WavFile`（PCM16/32、float32、奇数块 padding 解析）、麦克风/扬声器封装、`FlowPublishers`/`FlowCollectors`、`SentenceSplitter`（小数点保护、引号归属、纯标点过滤、超长软切）、零依赖自研 JSON 解析与序列化 `Json`；
  - `tela-fati-vad`：`VadEngine`/`StreamingVadEngine`/`KeywordSpotter` SPI、零模型内置 `AdaptiveVadEngine`（噪声底自适应 + 过零率 + 前导预卷缓冲 + 尾静音裁剪）；
  - `tela-fati-asr` / `tela-fati-llm` / `tela-fati-tts`：纯 SPI 接口（同步 + 基于 `Flow.Publisher` 的流式默认方法）；
  - `tela-fati-codec`：`NativeAudio` 五步加载器（ABI 版本强校验、`platformId()` 平台目录规范）、`TelaAudioLibrary` JNA Direct Mapping，以及 `AutoCloseable` 包装类 `OpusEncoder`/`OpusDecoder`（PLC/FEC）、`Mp3Encoder`/`Mp3Decoder`、`SpeexEncoder`/`SpeexDecoder`、`AudioResampler`（状态式流式 + 静态一次性重采样）、`PcmPreprocessor`、`OggOpusWriter`/`OggOpusReader`（自研 CRC 校验页封装/解封装、真实预跳过时间戳）、纯 Java `OpusPacketInfo` TOC 解析；JAR 自动打包当前平台 `native/` 产物（支持 `-Pbuild-native` 与 `-Pall-natives`）；
  - `tela-fati-local`：sherpa-onnx 适配（离线 SenseVoice ASR、流式 Zipformer ASR、Silero VAD、VITS TTS、KWS 关键词唤醒，自动跳过 <1KB 的 Git LFS 指针文件）、`OllamaLlmEngine`、`OpenAiLlmEngine`（OpenAI 兼容 SSE 流式）、`EdgeTtsEngine`（可取消）、`PcmTtsEngine`（将 MP3 输出 TTS 自动解码+重采样为指定采样率 PCM16，使 Edge TTS 可直接驱动 Realtime/Xiaozhi 语音服务端）；
  - `tela-fati-spring-boot-starter`：`tela.fati.*` 配置属性与自动装配（`@ConditionalOnMissingBean` 支持用户自定义替换）、`ChatSession`（历史轮数截断与系统提示词）、`TelaFatiPipeline`（分句流式合成、可取消）、`VoicePipeline`（半双工与基于代际 token 的全双工 barge-in，每次回答 `onResponseEnd` 严格一次）、`WakeWordGate`（唤醒词门控与超时回归）、`EmotionResolver`、`EngineSessionGuard`（跨端点会话并发信号量），以及两个协议服务端：
    - OpenAI Realtime 兼容端点 `/v1/realtime`（`tela.fati.realtime.enabled=true`）：`session.update`、`input_audio_buffer.append`（24kHz PCM16 base64 自动重采样到 VAD 采样率）、`response.cancel` 与完整下行事件，支持 `Authorization: Bearer` 鉴权；
    - xiaozhi-esp32 v1 WebSocket 端点 `/xiaozhi/v1/`（`tela.fati.xiaozhi.enabled=true`）：`hello`/`listen`（`manual` / `auto` / `realtime` 唤醒门控三模式）/`abort`、裸 Opus 二进制帧上行解码、下行 Opus 节奏发送与即时打断、`stt`/`tts`/`llm` 情绪消息；
  - `tela-fati-examples`：7 个开箱演示（`CodecDemoRunner` 零模型零网络 6 类编解码产物、`EdgeTtsDemoRunner` 支持 `.mp3`/`.wav`/`.opus` 输出、`LlmDemoRunner`、`PipelineDemoRunner`、`VadAsrDemoRunner`、`VoiceChatDemoRunner`、Spring Boot 启动入口）。
- **工程规范与质量门禁**：
  - `maven.compiler.release=21`，Surefire 与 `.mvn/jvm.config` 配置 JNA 所需的 `--enable-native-access=ALL-UNNAMED`；
  - Spotless（google-java-format AOSP 4 空格）与 Checkstyle（语义卫生/命名/禁 `System.out`/`printStackTrace`）绑定 `verify` 阶段与 CI；
  - `.editorconfig`、`.gitattributes`、`.gitignore`、Conventional Commits 与代码/文档同步规范；
  - GitHub 三平台 CI（Windows / Ubuntu / macOS）、Issue 表单模板与 PR 模板；
  - `README.md`、`docs/` 中文文档树（架构、native API、编解码指南、语音流水线与协议、构建打包及文档编写规范）与 `scripts/check-docs.sh` 自动校验；
  - Tag 自动发布工作流 `.github/workflows/release.yml`：推送 `v*` tag 自动在 4 个平台构建并自检内嵌 native 的 `tela-fati-codec` jar 与原生库 zip，跑全量 `clean verify` 后生成 `SHA256SUMS.txt` 并发布到 GitHub Releases。

### 修复（Fixed）

- 修复 `.github/ISSUE_TEMPLATE/bug_report.yml` 中未加引号的含冒号文本导致 YAML 解析失败的问题。
- 修复未引入 optional 的 `tela-fati-local` 时开启 Realtime/Xiaozhi 自动装配可能因 Handler 引用 `PcmTtsEngine` 触发类缺失的问题：两个自动配置类新增字符串形式 `@ConditionalOnClass(name = ...)` 优雅退出。

### 版本定位（替代旧版 Tela-Fati 的自研原生内核主线）

本版本是对 Tela Fati 原有代码线的独立自研重写并作为主线替换，保留 `io.github.lincanyitse` 坐标、Edge TTS 令牌生成算法（`EdgeTtsToken.java`，附参考向量测试）与语音引擎分层的概念模型，其余 Java 代码与 C wrapper 均为新写实现，不再依赖旧版的 `opus-java`/`jlayer` 原生封装方式。升级差异与迁移注意事项详见 [README.md](README.md#相比旧版的升级与迁移)。
