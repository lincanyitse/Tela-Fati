# 语音流水线与通信协议

本文说明引擎 SPI 契约、`TelaFatiPipeline` 与 `VoicePipeline` 的行为保证、唤醒词门控与会话并发控制，以及 `/v1/realtime`（OpenAI Realtime 兼容）和 `/xiaozhi/v1/`（xiaozhi-esp32）两个 WebSocket 协议服务端的完整报文映射。

## 目录

- [引擎 SPI 契约](#引擎-spi-契约)
- [本地与云端引擎实现一览](#本地与云端引擎实现一览)
- [分句合成 TelaFatiPipeline](#分句合成-telafatipipeline)
- [全双工打断 VoicePipeline](#全双工打断-voicepipeline)
- [唤醒词门控 WakeWordGate 与并发控制](#唤醒词门控-wakewordgate-与并发控制)
- [OpenAI Realtime 兼容服务端](#openai-realtime-兼容服务端)
- [xiaozhi-esp32 服务端](#xiaozhi-esp32-服务端)

---

## 引擎 SPI 契约

四个核心 SPI 模块只定义接口与纯 Java 默认方法，不含第三方运行时依赖。它们全部继承 `TelaEngine`（`String name()`、`boolean isRunning()`、`void close()`，`AutoCloseable`）。

| SPI 模块 | 接口 | 核心抽象方法 | 默认方法 / 扩展 |
| --- | --- | --- | --- |
| `tela-fati-vad` | `VadEngine` | `List<SpeechSegment> detect(byte[] pcm)`（非流式整段切分） | — |
| `tela-fati-vad` | `StreamingVadEngine extends VadEngine` | `Flow.Publisher<SpeechSegment> detect(Flow.Publisher<byte[]> audioStream)`、`int frameBytes()` | `detectEvents(Flow.Publisher<byte[]>)` 返回 `Flow.Publisher<VadEvent>`（含 `SPEECH_START` / `SPEECH_END` / `SPEECH_SEGMENT`；默认实现若不支持事件流抛 `UnsupportedOperationException`，`AdaptiveVadEngine` 与 `SherpaVadEngine` 均支持）；`detect(byte[])` 默认可借流式接口一次性实现 |
| `tela-fati-vad` | `KeywordSpotter extends AutoCloseable` | `String accept(byte[] pcm16)`（命中关键词返回词文本，未命中返回 `null`）、`void reset()` | `close()` 释放底层模型资源 |
| `tela-fati-asr` | `AsrEngine` | `String transcribe(SpeechSegment segment)` | — |
| `tela-fati-asr` | `StreamingAsrEngine extends AsrEngine` | `Flow.Publisher<TelaFatiEvent> transcribe(Flow.Publisher<SpeechSegment> segments)` | 默认 `transcribe(SpeechSegment)` 收集流式事件中的 `TranscriptEvent` 文本拼接返回 |
| `tela-fati-llm` | `LlmEngine` | `String chat(String prompt, Map<String, Object> options)` | — |
| `tela-fati-llm` | `StreamingLlmEngine extends LlmEngine` | `Flow.Publisher<TelaFatiEvent> chatStream(String prompt, Map<String, Object> options)` | 默认 `chat(prompt, options)` 通过订阅 `chatStream` 收集全部 `TextEvent` 文本拼接返回；`chatStream` 实现约定发送若干 `LlmDeltaEvent`（实现 `TextEvent`）与恰好一个 `LlmDoneEvent` 结束标记 |
| `tela-fati-tts` | `TtsEngine` | `byte[] synthesize(String text, Map<String, Object> options)` | `outputEncoding()`（默认 `"pcm16"`，Edge TTS 覆写为 `"mp3"`）、`outputSampleRate()`（默认 `24000`）、`outputChannels()`（默认 `1`）——调用方据此知道 `synthesize` / `synthesizeStream` 吐出的 `byte[]` 是裸 PCM 还是 MP3 压缩字节 |
| `tela-fati-tts` | `StreamingTtsEngine extends TtsEngine` | `Flow.Publisher<byte[]> synthesizeStream(String text, Map<String, Object> options)` | 默认 `synthesize(text, options)` 收集全部音频块拼接返回 |

`options` 常用键约定（自定义实现可扩展）：
- LLM（`OpenAiLlmEngine` / `OllamaLlmEngine` / `AnthropicLlmEngine` 实现读取以下键）：`"model"`（覆盖构造时的模型名）、`"system"`（字符串；OpenAI 兼容放首条 `role="system"` 消息，Anthropic 放请求体顶层 `system` 字段并合并历史中的 system 消息）、`"messages"`（`List` 形式的 `{role, content}` 历史消息）、`"temperature"`（浮点数温度）、`"max_tokens"`（Integer 最大生成 token 数）。此外 OpenAI 兼容与 Anthropic 均支持 `"extraBody"`/`"extra-body"`（Map，透传厂商私有参数，不覆盖 `messages`/`stream`/`model`/`system` 等保护字段；值为 `null` 可移除构造默认注入的同名参数），`OpenAiLlmEngine` 还支持 `"includeReasoning"`/`"include_reasoning"`（默认 `false` 忽略 `delta.reasoning_content`，设 `true` 额外作为 `LlmDeltaEvent` 发出）。
- TTS：具体实现相关（如 `EdgeTtsEngine` 读取 `voice`/`rate`/`pitch`/`volume`；`OpenAiTtsEngine` 读取 `voice`/`instructions`/`speed`；`VolcengineTtsEngine` 读取 `speaker`/`voice_instruction`/`emotion`/`speed_ratio`/`req_model`；`QwenRealtimeTtsEngine` 读取 `voice`/`mode`/`language_type`/`speech_rate`/`pitch_rate`/`instructions`；详见 [providers-and-models.md](providers-and-models.md)）。

---

## 本地与云端引擎实现一览

`local` 模块（`tela-fati-local`）提供的现成实现（云端/WS 引擎的协议帧与参数键全表见 [providers-and-models.md](providers-and-models.md)）：

| 能力 | 实现类 | 底层 | 需要模型文件 | 需要网络 | 输出格式说明 |
| --- | --- | --- | --- | --- | --- |
| VAD | `AdaptiveVadEngine`（位于 `tela-fati-vad`，非 `local`） | 纯 Java 能量（dB）+ 过零率 + 自适应噪声底 + pre-roll 前导缓冲 | 否 | 否 | 输出 PCM16 `SpeechSegment` |
| VAD | `SherpaVadEngine` | sherpa-onnx Silero VAD | `silero_vad.onnx` | 否 | 支持 `frameBytes()` 与事件流 |
| 离线 ASR | `SherpaAsrEngine` | sherpa-onnx OfflineRecognizer（默认 SenseVoiceSmall 配置，`auto` 语言 + 逆文本正则化 ITN） | 模型 onnx + `tokens.txt` | 否 | `transcribe` 返回 trim 后文本 |
| 流式 ASR | `SherpaStreamingAsrEngine` | sherpa-onnx OnlineRecognizer（Zipformer 等流式模型） | `encoder*.onnx` / `decoder*.onnx`（前缀 `encoder`/`decoder`）+ `tokens.txt` | 否 | 同时实现 `StreamingAsrEngine` 与可单段 `transcribe` |
| 唤醒词 KWS | `SherpaKeywordSpotter` | sherpa-onnx KeywordSpotter | 模型目录下 `encoder*`/`decoder*`/`tokens.txt` + `keywords.txt`（或构造参数指定 `keywordsFile`） | 否 | `accept(byte[] pcm16)` 返回命中文本或 `null` |
| LLM | `OllamaLlmEngine` | **继承 `OpenAiLlmEngine`**：调 Ollama 自带的 OpenAI 兼容接口 `/v1/chat/completions`（`apiKey=null`，不带 `Authorization` 头）；默认地址/模型常量为 `DEFAULT_BASE_URL`（`http://localhost:11434`）与 `DEFAULT_MODEL`（`qwen2.5:7b`） | 否（需本地/远端运行 Ollama 服务） | 本机/局域网 HTTP | `baseUrl` 支持 `http://localhost:11434`（自动补成 `/v1/chat/completions`）或 `http://localhost:11434/v1`；SSE 流解析为 `LlmDeltaEvent` |
| LLM | `OpenAiLlmEngine` | 任意 OpenAI 兼容 `/chat/completions`（`resolveEndpoint`：已含资源后缀原样使用，最后一段为版本段 `v1`/`v3`/`v4`/`v1beta` 或 `openai` 时直接补后缀，其余补 `/v1` 前缀；默认地址/模型常量为 `DEFAULT_BASE_URL`=`https://api.openai.com`、`DEFAULT_MODEL`=`gpt-4o-mini`） | 否 | 需要 HTTP 可达 | JDK `HttpClient` `BodyHandlers.ofInputStream()` + `SseEventReader` 独立守护线程 `"tela-llm-stream"` 读 SSE；发 `LlmDeltaEvent` 增量，完成发一次 `LlmDoneEvent(fullText, finishReason)`；`Subscription.cancel()` 立即关闭响应输入流中止底层 HTTP 读取；构造默认 `extraBody` + `options.extraBody` 合并（保护 `messages`/`stream`）；默认忽略 `reasoning_content` |
| LLM | `AnthropicLlmEngine` | Anthropic Claude 原生 `POST /v1/messages`（`x-api-key` + `anthropic-version: 2023-06-01`，默认模型 `claude-haiku-5-5`，`max_tokens` 默认 4096） | 否 | 需要外网可达 Anthropic | `system` 放顶层、`messages` 仅含 `user`/`assistant`；`SseEventReader` 只取 `content_block_delta` 中 `text_delta` 发 `LlmDeltaEvent`，忽略 `thinking_delta`，在 `message_stop`（或正常 EOF）发一次 `LlmDoneEvent`；`error` 事件/非 200 走 `onError`（不泄露 API Key） |
| ASR | `OpenAiAsrEngine` | OpenAI 兼容 `POST /v1/audio/transcriptions`（multipart/form-data，`file` 字段用 `WavFile.toBytes` 打 WAV，`response_format=json`） | 否 | 需要 ASR 服务可达 | `api-key` 可空（非空发 Bearer，兼容本地网关）；HTTP 200 取 `text` 返回 `strip()`；非 200 抛带状态码与服务端 message 的 `IllegalStateException` |
| ASR | `DashScopeAsrEngine`（`StreamingAsrEngine`） | 百炼 OpenAI 兼容 `/compatible-mode/v1/chat/completions`，`input_audio` Data URI（`data:audio/wav;base64,...`）+ 顶层 `asr_options` | 否 | 需要外网可达百炼 | 非流式 `stream:false` 解析 `message.content`（兼容 String/List/内嵌 JSON 字符串）；流式 `stream:true` 读 SSE `delta.content` 增量累计发 `partialTranscript` 快照，段末发 `finalTranscript`；Base64 编码后超 10MB 防御报错 |
| ASR | `QwenRealtimeAsrEngine`（`StreamingAsrEngine`） | **千问 WebSocket 实时 ASR**（默认 `qwen3-asr-flash-realtime`，`/api-ws/v1/realtime?model=...`），JDK `WebSocket` | 否 | 需要外网可达百炼 WS | `session.update`→`session.updated` 握手；PCM 自动重采样到 `sample-rate`（默认 16k）按 100ms 发 `input_audio_buffer.append`；`manual` 模式每段发 `commit`，`server_vad` 模式用 `turn_detection` 由服务端切句；partial 取 `text+stash`，final 取 `transcript`，`session.finish`→`session.finished` 完成并关连接 |
| ASR | `ParaformerWsAsrEngine`（`StreamingAsrEngine`） | **Paraformer / Fun-ASR 双工 WebSocket ASR**（`/api-ws/v1/inference`，`task:"asr", function:"recognition"`） | 否 | 需要外网可达百炼 WS | `run-task`（必带 `payload.input:{}`）→ 等 `task-started` → 发送 **二进制帧** PCM16（自动重采样）→ `finish-task` → 等 `task-finished`；`sentence_end` 映射 final/partial，`heartbeat` 忽略；可选 `realtime-pacing` 节流 |
| TTS | `OpenAiTtsEngine` | OpenAI 兼容 `POST /v1/audio/speech`（OpenAI、SiliconFlow、自部署 Kokoro/Speaches 网关） | 否 | 需要 TTS 服务可达 | `response-format="mp3"`（默认，`outputEncoding="mp3"`）或 `"pcm"`（24kHz 裸 PCM16，`outputEncoding="pcm16"`）；支持 `instructions`、`speed` 与 `extra-body`；`ofInputStream` 8192B 边收边发，`cancel()` 关流 |
| TTS | `DashScopeTtsEngine` | 百炼 HTTP SSE（`X-DashScope-SSE: enable`），`qwen3-tts*` 走 `multimodal-generation/generation`，其它走 `SpeechSynthesizer`（`format=pcm`） | 否 | 需要外网可达百炼 | 恒输出 `pcm16`（Qwen3 固定 24kHz，SpeechSynthesizer 取 `sample-rate` 默认 24k）；解析 SSE `output.audio.data` Base64 经 `Pcm16Aligner` 偶数字节对齐下发；**忽略尾帧 `audio.url` 不重复下载**；非空错误 `code` 走 `onError` |
| TTS | `QwenRealtimeTtsEngine` | **千问 WebSocket 实时 TTS**（默认 `qwen3-tts-flash-realtime`，`/api-ws/v1/realtime?model=...`），JDK `WebSocket` | 否 | 需要外网可达百炼 WS | 每次合成独立 WS：`session.update`（`voice`/`mode`/`language_type`/`response_format`/`sample_rate` 等）→ `session.updated` → 链式保序发 `input_text_buffer.append`/`commit`/`session.finish`；`response.audio.delta` 解码实时下发，`session.finished` 完成，`error` 走 `onError`；支持 `instructions`（instruct 模型） |
| TTS | `CosyVoiceWsTtsEngine` | **CosyVoice 双工 WebSocket TTS**（`/api-ws/v1/inference`，`function:"SpeechSynthesizer"`） | 否 | 需要外网可达百炼 WS | `run-task` → `task-started` → 链式发一条 `continue-task` + `finish-task` → **WebSocket 二进制帧**音频下发（默认 `format=pcm` 输出裸 PCM16，可配 `mp3`），`task-finished` 完成，`task-failed` 报错；支持 `volume`/`rate`/`pitch`/`enable-ssml` 与 `extra-parameters` |
| TTS | `VolcengineTtsEngine` | 火山豆包 V3 单向 HTTP SSE `https://openspeech.bytedance.com/api/v3/tts/unidirectional/sse` | 否 | 需要外网可达火山 | 鉴权 `X-Api-Key`（配 `api-key`）或 `X-Api-App-Id`+`X-Api-Access-Key`；头 `X-Api-Resource-Id`（默认 `seed-tts-2.0`）+ `X-Api-Request-Id`；`req_params` 支持 `speaker`/`voice_instruction`/`emotion`/`speed_ratio`/`extra-body`；`352` 音频帧解码、`351` 字幕忽略、`152`/`20000000` 完成、`153`/非零码报错；`format=mp3`（默认）或 `pcm` |
| ASR 装饰器 | `PunctuatingAsrEngine` | 包装任意 `AsrEngine` + `PunctuationRestorer`（本地默认实现 `SherpaPunctuationRestorer` 用 sherpa `OfflinePunctuation` CT-Transformer） | 标点模型（仅 `SherpaPunctuationRestorer` 需要） | 否（标点模型本地推理） | 底层 `transcribe` 非空白时交给 `restorer.addPunctuation` 补标点，结果为空回退原文本；`close()` 幂等关闭 delegate 与 restorer；由 `tela.fati.punctuation.*` 自动装配包装 |
| TTS | `EdgeTtsEngine` | Microsoft Edge 在线 TTS WebSocket | 否 | 需要外网 | `outputEncoding() = "mp3"`（24kHz MP3 流式分片）；长文本自动切分多段请求；`cancel()` 中止 WebSocket |
| TTS | `SherpaTtsEngine` | sherpa-onnx OfflineTts VITS | `model.onnx` + `tokens.txt`（`lexiconPath` 可为空字符串，模型需要时再给 `lexicon.txt`） | 否 | 原始 PCM16（采样率由模型决定，`sampleRate()` / `outputSampleRate()` 可查） |
| TTS 适配器 | `PcmTtsEngine` | 包装任意 `StreamingTtsEngine` + 自研 `Mp3Decoder` + `AudioResampler` | 否 | 否 | **统一输出 `"pcm16"`、单声道、指定 `targetSampleRate` 的 PCM16**：delegate 已是目标采样率 PCM16 时直接透传，否则对 MP3 流边解码边重采样；`close` 会同时关闭 delegate。静态工厂 `PcmTtsEngine.ensurePcm(delegate, targetRate)` 封装“已是目标采样率 PCM16 则原样返回、否则包装”的判断，协议 Handler 直接复用它 |

`ModelFiles` 工具约定：在模型目录查找 `prefix*.onnx` 时**自动跳过体积 <= 1024 字节的 Git LFS 指针文件**并优先选择名字含 `int8` 的真实模型（大小 >1024 字节）；`requireText` 校验文本文件真实存在。这能防止用户 clone 模型仓库忘记 `git lfs pull` 时把 133 字节的文本指针当成 onnx 模型塞给推理引擎造成难懂的 native 崩溃。

---

## 分句合成 TelaFatiPipeline

`TelaFatiPipeline(StreamingLlmEngine llm, StreamingTtsEngine tts)`（或第三个参数 `maxSentenceLength`，默认 `SentenceSplitter.DEFAULT_MAX_LENGTH = 50`）：

三种 `speak` 重载均返回 `Flow.Publisher<byte[]>`（元素为 TTS 输出的音频块，具体编码格式取决于注入的 TTS——若需要纯 PCM 请先套 `PcmTtsEngine`）：
1. `speak(String prompt)`：无对话历史，空 `llmOptions`/`ttsOptions`；
2. `speak(String prompt, ChatSession session)`：借助 `session.chatStream(prompt)` 让 LLM 带上会话历史与系统提示词，并把本轮问答记入 `ChatSession` 历史；
3. `speak(String prompt, Map<String, Object> llmOptions, Map<String, Object> ttsOptions)`：显式传入 LLM 与 TTS 选项。

`SentenceSplitter` 分句规则（测试见 `SentenceSplitterTest`）：
- **硬边界**：中文 `。！？`、英文 `!?`（以及对应的换行边界）；英文小数点（如 `3.14`）不切分；句末紧跟的引号/括号闭合符（`"”'’）)】]》」』`）自动归入前一句。
- **软切保护**：单句累积长度达到 `maxLength`（默认 50 字符）时，优先在往回找到的空格、逗号 `,`/`，`、顿号 `、`、分号 `;`/`；` 处切开（搜索窗口在 `[maxLength/2, maxLength]` 之间），找不到才硬切 `maxLength`，避免没有标点的长句无限积压。
- **纯标点与空白过滤**：切出的候选片段先 `strip()`，再经 `hasSpeakableChar` 检查必须含有可朗读字符（字母/数字/汉字等），像孤立的 `"。"`、`"！"` 或纯换行空白**不会**送给 TTS 产生无意义杂音。
- `finish()`（流结束）：把缓冲中剩余未闭合尾巴（如 `"尾巴"`）同样在含可朗读字符时发出。

`SentenceToSpeech` 订阅器内部维护 `activeSub` 与 `cancelled` 标志：下游取消时会取消当前 LLM 流和当前正在等待的 TTS 合成订阅；单句 TTS 合成内部用 `CountDownLatch` 等待并设置超时保护，避免某句 TTS 卡死导致整个会话永久悬挂。

---

## 全双工打断 VoicePipeline

构造器：
- `new VoicePipeline(vad, asr, llm, tts)`
- `new VoicePipeline(vad, asr, llm, tts, chatSession)`（传 `ChatSession` 时回复合成走带对话历史的 `respondPipeline.speak(text, chatSession)`）

两种用法：
1. 半双工 `listenAndRespond(Flow.Publisher<byte[]> micFrames, Consumer<String> onUserText)`：返回 `Flow.Publisher<byte[]>`，VAD 每切出一句 -> ASR 转写 -> 回调 `onUserText(text)` -> LLM+分句+TTS -> 音频流输出。
2. 全双工 `listenAndRespond(Flow.Publisher<byte[]> micFrames, Callbacks callbacks)`：适合实时麦克风与 WebSocket 连接。核心保证：
   - **VAD 不阻塞**：调用方在麦克风回调/WS 收包线程往上游 submit 音频即可，ASR/LLM/TTS 在专用工作线程执行；
   - **即时 barge-in**：新 `SPEECH_START` 到来且当前正在回答时，立即递增代际、取消旧回复的 LLM/TTS 订阅并回调 `onBargeIn()`，旧回复的 `onResponseEnd()` 立即结算一次；
   - **代际隔离**：每次新回复绑定新的 `DuplexSession`（记录自己的 `generation`），异步回调先比对 `generation == 当前代际` 才允许向下游发音频或文本事件；
   - **严格一次 `onResponseEnd`**：正常完成、异常、主动取消、被下一次回答顶掉，每条回答的 `onResponseEnd` 回调**有且仅有一次**。

---

## 唤醒词门控 WakeWordGate 与并发控制

### `WakeWordGate`（构造自 `KeywordSpotter`，或 `WakeWordGate.disabled()`）

状态与核心方法：
- `isEnabled()`：是否启用了关键词模型（`disabled()` 时恒 `false`，`accept` 恒放行返回 `true`）。
- `arm()`：重新进入“待唤醒”状态并 `spotter.reset()`。
- `isAwaitingWake()`：当前是否还在等待唤醒词命中。
- `accept(byte[] pcm16Frame)`：核心门控：
  - 未启用或不在 `isAwaitingWake` 状态 -> 直接返回 `true`（音频放行进对话 VAD）；
  - 待唤醒时 -> 把帧交给 `KeywordSpotter.accept(pcm16)`，命中则退出待唤醒状态、回调命中监听并返回 `true`（**命中帧本身也放行进入对话**，不丢字头）；未命中返回 `false`（**拦截该帧**，不送 VAD，环境闲聊不会误触发对话）。
- `touch()`：有用户活动/语音时刷新空闲计时。
- `setConversing(boolean conversing)`：标记当前处于多轮对话中（`true` 时即便超过 `sessionTimeoutSeconds` 也不会自动回待唤醒）。
- `checkTimeout()`：待唤醒/唤醒后空闲计时超过阈值时自动回到 `arm()` 待唤醒状态（默认阈值 `tela.fati.wake-word.session-timeout-seconds=30` 秒）。
- `close()`：幂等关闭，释放 `KeywordSpotter`。

在 xiaozhi 协议端点中，`WakeWordGate` 被用于 `listen` 消息 `mode: "realtime"` 模式：收到 `listen start/detect` 且 `mode="realtime"` 时 `wakeGate.arm()`，之后上行解码出的 PCM 必须先过 `wakeGate.accept` 才送 VAD。

### `EngineSessionGuard`

基于 `Semaphore` 的全进程会话并发许可证管理，构造参数 `maxSessions`（`tela.fati.max-sessions`，默认 `1`）。Realtime 和 Xiaozhi 两个 Handler 共用 Spring 容器中的同一个 `EngineSessionGuard` Bean：
- 连接建立（`afterConnectionEstablished`）尝试 `tryAcquire`：拿不到许可证则发送协议错误或关闭帧后关闭 WebSocket（不排队堆积占内存）；
- 连接关闭（`afterConnectionClosed`）`release()` 归还许可。

---

## OpenAI Realtime 兼容服务端

实现 OpenAI Realtime API（GA 形状）的**服务端子集**，便于用兼容 Realtime 协议的客户端（网页麦克风 demo、自研终端等）直接连接自己的 Java 后端。

### 启用与连接参数

- 路径：`/v1/realtime`（注意**无尾斜杠**）。
- 开启条件（缺一不可）：
  - `tela.fati.realtime.enabled=true`；
  - `--spring.main.web-application-type=servlet`（或应用中本来就有 Spring MVC Web 环境）；
  - Spring 上下文中存在 `StreamingVadEngine`、`AsrEngine`、`StreamingLlmEngine`、`StreamingTtsEngine` 四个 Bean。
- 鉴权：当 `tela.fati.realtime.api-key` 非空时，WebSocket 握手请求头必须包含精确字符串 `Authorization: Bearer <api-key>`；不匹配则发送 `type="error"`（`code="invalid_api_key"`）并关闭连接。
- 音频协议格式：
  - 上行（客户端 -> 服务端）：**24kHz、单声道、PCM16 小端**音频，Base64 后放在 JSON `audio` 字段。服务端内部用 `AudioResampler` 把 **24kHz 重采样到 `ENGINE_RATE = 16000` Hz**（`RealtimeWebSocketHandler.ENGINE_RATE`）后送 VAD/ASR（重采样后端由 `tela.fati.codec.resample-backend` 决定）。因此接入自定义 `StreamingVadEngine` Bean 时请让其工作采样率为 16kHz（默认 `tela.fati.vad.sample-rate` 就是 16000）。
  - 下行（服务端 -> 客户端）：**24kHz、单声道、PCM16 小端**音频，Base64 编码在 `response.audio.delta` 的 `delta` 字段。如果配置的 TTS 不是原生 24kHz PCM16（例如 Edge TTS 是 MP3，或本地 VITS 是 44.1kHz），Handler 自动套一层 `new PcmTtsEngine(tts, 24000)` 解码+重采样成 24kHz PCM16。

### 客户端 -> 服务端事件

由 `RealtimeServerProtocol.parseClientEvent(String json)` 解析（纯函数；非法 JSON、未知 type 返回 `ClientEvent.Unknown(type)`，服务端记 debug 日志并忽略，**不抛异常、不断开连接**）：

| 客户端 `type` | 解析结果 | 服务端处理与响应 |
| --- | --- | --- |
| `session.update` | `ClientEvent.SessionUpdate(instructions, voice)` | 读取 `session.instructions` 与声音配置（声音字段优先 `session.audio.output.voice`，兼容旧字段 `session.voice`）。当前 Handler 在 `instructions != null` 时调用 `connection.chat.setSystemPrompt(instructions)` 更新系统提示词，并回服务端事件 `session.updated`（注：`voice` 仅被解析进记录，当前版本不会在运行期替换已注入 TTS 实例的音色） |
| `input_audio_buffer.append` | `ClientEvent.AudioAppend(byte[] pcm24k)` | `audio` 字段 Base64 解码（非法 Base64 转为 `Unknown("<invalid-base64>")` 忽略），送入上行重采样器再喂给 `VoicePipeline` |
| `response.cancel` | `ClientEvent.ResponseCancel()` | 取消当前正在进行的回复，触发当前回复结束状态 `cancelled` |
| 其它任何 `type` | `ClientEvent.Unknown(type)` | 忽略，保持连接（例如 `input_audio_buffer.commit`、`response.create` 等当前版本作为未知事件宽容忽略） |

### 服务端 -> 客户端事件

均由 `RealtimeServerProtocol` 静态方法生成 JSON 文本帧（`id` 由 `newId(prefix)` 生成 `"<prefix>_<UUID去横线>"` 形式）：

| 事件 `type` | 字段 | 触发时机 |
| --- | --- | --- |
| `session.created` | `session: {id, object: "realtime.session", model}` | 连接建立成功 |
| `session.updated` | `session: {id}` | 收到并处理 `session.update` |
| `input_audio_buffer.speech_started` | — | 上行 VAD 检出用户说话开始（`onSpeechStart` 回调） |
| `input_audio_buffer.speech_stopped` | — | 上行 VAD 检出语音段结束 |
| `conversation.item.input_audio_transcription.completed` | `item_id`, `transcript` | ASR 识别出一句用户文本（`onUserText` 回调） |
| `response.created` | `response: {id}` | 开始生成一条新回复 |
| `response.audio.delta` | `response_id`, `delta`（24kHz PCM16 base64） | 每块 TTS 合成 PCM 就绪时发送（打断后旧 generation 的迟到音频已被拦截，不会发出） |
| `response.done` | `response: {id, status}`（`status` 为 `"completed"` 或 `"cancelled"`） | 每条回复结束（严格一次） |
| `error` | `error: {type?, code, message}` | 鉴权失败或运行期错误上报 |

### 最小测试方式

启动示例服务端（Git Bash，在项目根目录）：

```bash
./mvnw -B -pl tela-fati-examples -am clean package
java --enable-native-access=ALL-UNNAMED \
  -jar tela-fati-examples/target/tela-fati-examples-1.0-SNAPSHOT.jar \
  --spring.main.web-application-type=servlet \
  --server.port=8080 \
  --tela.fati.realtime.enabled=true \
  --tela.fati.realtime.api-key=test123 \
  --tela.fati.tts.provider=edge \
  --tela.fati.llm.provider=ollama
```

握手时带请求头 `Authorization: Bearer test123` 连接 `ws://localhost:8080/v1/realtime`。服务端默认允许跨域（`setAllowedOrigins("*")`），方便浏览器端调试页直连。

---

## xiaozhi-esp32 服务端

实现开源硬件项目 xiaozhi-esp32 的 WebSocket 协议 v1（依据其官方文档 `docs/websocket_zh.md`）。编码全部走自研 C wrapper Opus 编解码，无需 `opus-java`。

### 启用与连接参数

- 路径：`/xiaozhi/v1/`（**末尾必须带 `/`**！WebSocket 客户端若连 `/xiaozhi/v1` 会因 Spring 路径匹配失败而 404）。
- 开启条件：`tela.fati.xiaozhi.enabled=true` + servlet Web 环境 + VAD/ASR/LLM/TTS 四引擎 Bean 齐备。
- 鉴权：当 `tela.fati.xiaozhi.api-key` 非空时，握手请求头 `Authorization` 必须等于 `"Bearer " + apiKey`。设备端通常用 `Authorization: Bearer <token>` 头配置服务端 token。
- 帧格式：
  - **文本帧**：UTF-8 JSON；
  - **二进制帧**：**v1 裸 Opus 压缩包**（payload 直接就是一个 Opus packet，**没有**版本号/序号/时间戳二进制头！这与 xiaozhi v2/v3 二进制帧协议头不同，对接 ESP32 固件时请把协议版本设为 1）。上行解码失败只记 WARN 日志丢弃该帧，不断连。

### 上行参数（`codec.*` 配置与设备 `hello` 协商）

- 默认上行 Opus 解码采样率：`tela.fati.codec.uplink-sample-rate`（默认 `16000` Hz）。
- 设备发送 `hello` 时会读取 `audio_params.sample_rate`（默认 16000）与 `audio_params.frame_duration`（默认 60）。若 `hello` 的 `sample_rate` 是合法 Opus 采样率（8000/12000/16000/24000/48000），服务端会用新采样率**重建上行 `OpusDecoder`** 适配设备实际编码采样率。
- 下行参数（服务端 -> 设备）：
  - 下行 Opus 编码采样率：`tela.fati.codec.downlink-sample-rate`（默认 `24000` Hz，服务端 `hello` 响应的 `audio_params.sample_rate` 同步填此值）；
  - 下行比特率：`tela.fati.codec.downlink-bitrate`（默认 `24000` bps）；
  - 下行帧长：`tela.fati.codec.downlink-frame-duration-ms`（默认 `60` ms）；
  - 下行发送节流间隔：`tela.fati.codec.pacing-ms`（默认 `55` ms，略小于 60ms 帧长以轻微前瞻缓冲抵消网络抖动；内部为守护发送线程按节奏取 PCM 帧编码发送）。
- 下行 TTS PCM 归一化：如果注入的 TTS 不是与下行采样率一致的 PCM16（如 Edge TTS 输出 MP3），自动用 `PcmTtsEngine(tts, downRate)` 解码+重采样，所以 `tela.fati.tts.provider=edge` 开箱即可给 ESP32 发 Opus 语音。

### 客户端 -> 服务端 JSON 消息

由 `XiaozhiProtocol.parseDeviceEvent` 解析：

| `type` | JSON 字段 | 对应记录与行为 |
| --- | --- | --- |
| `hello` | `version`（默认 1）、`audio_params.sample_rate`（默认 16000）、`audio_params.frame_duration`（默认 60） | `DeviceEvent.Hello`：按设备采样率调整上行 Opus 解码器；回复服务端 `hello`（含 `session_id`、`transport: "websocket"`、`audio_params: {format:"opus", sample_rate:下行采样率, channels:1, frame_duration:下行帧长}`） |
| `listen` | `state`（`start` / `detect` / `stop`）、`mode`（`auto` / `manual` / `realtime`，缺省 `auto`）、`text`（可选文本） | `DeviceEvent.Listen`：见下方三种模式说明 |
| `abort` | `reason` | `DeviceEvent.Abort`：立即打断当前 TTS 播放与 LLM 生成，发送 `tts stop` |
| 其它 | — | `DeviceEvent.Unknown`，忽略（兼容设备端发的 `iot` 等未接入消息时不崩） |

### `listen` 三种模式的行为细节

| 模式 | 触发 JSON | 行为 |
| --- | --- | --- |
| `manual`（按键说话） | `{"type":"listen","state":"start","mode":"manual"}` 开始，`state:"stop"` 结束 | 累积期间解码出的全部 PCM 到 `manualBuffer`；收到 `stop` 后统一送 ASR 转写（时长 < 100ms 直接忽略）、发 `stt` 消息并开始一轮回复（`TelaFatiPipeline` 按句合成） |
| `auto`（服务端 VAD 切句） | `{"type":"listen","state":"start","mode":"auto"}` | 建立/复用 `VoicePipeline` VAD 流，由服务端 VAD 自动切句；每句结束送 ASR，回 `stt` 后合成回复；打断依赖设备端发起 `abort` 消息（半双工 auto） |
| `realtime`（唤醒词门控 + 全双工） | `{"type":"listen","state":"start","mode":"realtime"}` | `WakeWordGate.arm()` 进入待唤醒：上行 Opus 解码后先过 `wakeGate.accept`（未命中关键词的音频直接丢弃，不进 VAD）；命中唤醒词后进入对话，并支持全双工 barge-in 打断当前播放 |

### 服务端 -> 设备 JSON 消息

| 生成方法 | 示例 JSON 结构 | 用途 |
| --- | --- | --- |
| `serverHello(sessionId, sampleRate, frameDurationMs)` | `{"type":"hello","session_id":"...","transport":"websocket","audio_params":{"format":"opus","sample_rate":24000,"channels":1,"frame_duration":60}}` | 握手响应 |
| `stt(sessionId, text)` | `{"type":"stt","session_id":"...","text":"用户说的话"}` | 告知设备识别出的用户文本 |
| `tts(sessionId, "start")` | `{"type":"tts","session_id":"...","state":"start"}` | 开始推送下行二进制 Opus 音频帧之前发送 |
| `ttsSentenceStart(sessionId, text)` | `{"type":"tts","session_id":"...","state":"sentence_start","text":"这一句文字"}` | 每句 TTS 开始发送前下发同步字幕（设备屏幕显示） |
| `tts(sessionId, "stop")` | `{"type":"tts","session_id":"...","state":"stop"}` | 当前回复音频全部发完、被 `abort` 或被打断时发送 |
| `llm(sessionId, emotion)` | `{"type":"llm","session_id":"...","emotion":"happy","text":"😀"}` | 情绪表情消息：`beginResponse` 开始一轮新回复时按用户文本 `lastUserText` 经 `EmotionResolver`（默认关键词启发式）推断 `emotion`，`text` 字段由 `emojiOf` 映射表填充（`happy`→😀、`sad`→😢、`angry`→😠、`scared`→😨、`surprised`→😮、`sleepy`→😪、`loving`→😘、其它默认🙂） |

下行保证：
- 每轮新回复 `beginResponse` 都会取消上一轮的发送器（旧发送器通过 `aborted` AtomicBoolean 立刻停止发送剩余 PCM 队列并调用 `abortAndSendTtsStopOnce()`）；
- 一轮回复的 `tts start` 与 `tts stop` 配对（`stop` 由 `AtomicBoolean` 守卫严格只发一次）；
- 流结束时对最后一帧不足 `downlinkFrameDurationMs` 的 PCM 补零成整帧再编码成最后一个 Opus 包发出，保证尾音不丢。
