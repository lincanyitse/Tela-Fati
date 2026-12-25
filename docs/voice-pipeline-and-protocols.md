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
| `tela-fati-asr` | `AsrEngine` | `String transcribe(SpeechSegment segment)` | `default transcribe(segment, Duration timeout, BooleanSupplier cancelled)`（默认委托旧 `transcribe(segment)`）；`default boolean supportsStreamingSession()`（默认 `false`）；`default openStreamingSession(Consumer<TranscriptEvent>)` / `openStreamingSession(listener, onError)`（默认抛 `UnsupportedOperationException`） |
| `tela-fati-asr` | `StreamingAsrEngine extends AsrEngine` | `Flow.Publisher<TelaFatiEvent> transcribe(Flow.Publisher<SpeechSegment> segments)` | 默认 `transcribe(SpeechSegment)` 收集流式事件中的 `TranscriptEvent` 文本拼接返回 |
| `tela-fati-asr` | `StreamingAsrSession extends AutoCloseable`（由支持会话的引擎 open 返回） | `void push(SpeechSegment segment)`、`CompletableFuture<String> endSegment()`、`boolean isOpen()`、`void close()` | `default pushSegment(SpeechSegment)` = `push` + `endSegment`；实现方覆写 `AsrEngine.supportsStreamingSession()` 返回 `true` 并提供会话 |
| `tela-fati-llm` | `LlmEngine` | `String chat(String prompt, Map<String, Object> options)` | — |
| `tela-fati-llm` | `StreamingLlmEngine extends LlmEngine` | `Flow.Publisher<TelaFatiEvent> chatStream(String prompt, Map<String, Object> options)` | 默认 `chat(prompt, options)` 通过订阅 `chatStream` 收集全部 `TextEvent` 文本拼接返回；`chatStream` 实现约定发送若干 `LlmDeltaEvent`（实现 `TextEvent`）与恰好一个 `LlmDoneEvent` 结束标记 |
| `tela-fati-tts` | `TtsEngine` | `byte[] synthesize(String text, Map<String, Object> options)` | `outputEncoding()`（默认 `"pcm16"`，Edge TTS 覆写为 `"mp3"`）、`outputSampleRate()`（默认 `24000`）、`outputChannels()`（默认 `1`）——调用方据此知道 `synthesize` / `synthesizeStream` 吐出的 `byte[]` 是裸 PCM 还是 MP3 压缩字节 |
| `tela-fati-tts` | `StreamingTtsEngine extends TtsEngine` | `Flow.Publisher<byte[]> synthesizeStream(String text, Map<String, Object> options)` | 默认 `synthesize(text, options)` 收集全部音频块拼接返回；Javadoc 明确块粒度/首块延迟取决于底层模型（HTTP chunked ≠ 模型流式）与 `Subscription.cancel()` 中止上游契约 |

`options` 常用键约定（自定义实现可扩展）：
- LLM（`OpenAiLlmEngine` / `OllamaLlmEngine` / `AnthropicLlmEngine` 实现读取以下键）：`"model"`（覆盖构造时的模型名）、`"system"`（字符串；OpenAI 兼容放首条 `role="system"` 消息，Anthropic 放请求体顶层 `system` 字段并合并历史中的 system 消息）、`"messages"`（`List` 形式的 `{role, content}` 历史消息）、`"temperature"`（浮点数温度）、`"max_tokens"`（Integer 最大生成 token 数）。此外 OpenAI 兼容与 Anthropic 均支持 `"extraBody"`/`"extra-body"`（Map，透传厂商私有参数，不覆盖 `messages`/`stream`/`model`/`system` 等保护字段；值为 `null` 可移除构造默认注入的同名参数），`OpenAiLlmEngine` 还支持 `"includeReasoning"`/`"include_reasoning"`（默认 `false` 忽略 `delta.reasoning_content`，设 `true` 额外作为 `LlmDeltaEvent` 发出）。
- TTS：具体实现相关（如 `EdgeTtsEngine` 读取 `voice`/`rate`/`pitch`/`volume`；`OpenAiTtsEngine` 读取 `voice`/`instructions`/`speed`；`VolcengineTtsEngine` 读取 `speaker`/`voice_instruction`/`emotion`/`speed_ratio`/`req_model`；`QwenRealtimeTtsEngine` 读取 `voice`/`mode`/`language_type`/`speech_rate`/`pitch_rate`/`instructions`；详见 [providers-and-models.md](providers-and-models.md)）。

### ASR 可取消重载与长连接流式会话（1.0.0-rc1 向后兼容新增）

面向服务端低延迟与可打断场景，`AsrEngine` 新增的方法**全部为 `default`**，不改变任何现有方法签名与默认行为：

1. **可取消/可限时重载 `transcribe(SpeechSegment segment, Duration timeout, BooleanSupplier cancelled)`**：
   - SPI 默认实现直接委托 `transcribe(segment)`（保证未改动的旧实现照常可用，但不承诺中止底层 IO）。
   - `OpenAiAsrEngine` 与 `DashScopeAsrEngine` 覆写为 `HttpClient.sendAsync` 异步请求 + 共享守护调度器：超时到期或 `cancelled` 每 50ms 轮询返回 `true` 时调用 `future.cancel(true)` 立即中止底层 HTTP exchange 并关闭响应流（不傻等配置的 `timeout-seconds`，也不依赖 `Future.cancel` 中断 socket read）。请求前已 `cancelled` 则不发请求直接抛 `IllegalStateException`；所有超时/取消/网络错误信息绝不包含 `api-key` 或 `Authorization`。
   - 旧 `transcribe(segment)` 仍走原 `requestTimeout`（`timeout-seconds`）同步请求路径，行为与异常文案完全不变。
2. **长连接流式会话 `StreamingAsrSession`**（`io.github.lincanyitse.telafati.asr`）：
   - 调用方先 `engine.supportsStreamingSession()` 探测（默认 `false`；`ParaformerWsAsrEngine` 与 `QwenRealtimeAsrEngine` 返回 `true`），通过 `engine.openStreamingSession(listener[, onError])` 打开会话。`PunctuatingAsrEngine` 刻意保留默认 `false`，避免绕过标点恢复直接消费裸会话事件。
   - `push(segment)` 把 16bit 单声道 PCM 追加到**当前切句**（非阻塞入队，同一轮可多次 `push`；奇数字节抛 `IllegalArgumentException`；已关闭抛 `IllegalStateException`）；`endSegment()` 切句定稿并立即返回 `CompletableFuture<String>`（定稿文本完成时返回；空切句立即以 `""` 完成且不发网络帧）；外层 VAD 已给完整 `SpeechSegment` 时用 `pushSegment(segment)`（= `push` + `endSegment`）。
   - 回调 `listener` 收 `TranscriptEvent`（`isPartial()` 区分 partial/final）。会话内由单一 worker **严格串行**处理每轮：单轮 partial 在 final 之前，不同轮次的 partial/final 不交错；`endSegment()` 的 future 只会在该轮 final 回调已下发后完成。
   - `close()` 幂等并立即 `ws.abort()` 释放底层连接（未完成 future 全部异常完成，**不触发** `onError`）；协议错误（如 `task-failed`）/传输断连/超时使 `isOpen()` 变 `false`，pending future 异常完成并**仅回调一次** `onError`（消息不含鉴权信息）。关闭底层引擎 `close()` 也会连带关闭其全部打开的会话。

```java
if (asr.supportsStreamingSession()) {
    try (StreamingAsrSession session = asr.openStreamingSession(
            ev -> { if (!ev.isPartial()) deliverFinal(ev.text()); },
            err -> onSessionBroken(err))) {
        String text1 = session.pushSegment(vadSeg1).get(3, TimeUnit.SECONDS);
        String text2 = session.pushSegment(vadSeg2).get(3, TimeUnit.SECONDS); // 复用同一条 WS，未重复握手
    }
}
// 非 WS 会话引擎走 HTTP 可取消重载：超时或 barge-in 取消标志翻转即真正中止底层 HTTP
String text = asr.transcribe(vadSeg, Duration.ofMillis(1500), bargeInFlag::get);
```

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
| ASR | `OpenAiAsrEngine` | OpenAI 兼容 `POST /v1/audio/transcriptions`（multipart/form-data，`file` 字段用 `WavFile.toBytes` 打 WAV，`response_format=json`） | 否 | 需要 ASR 服务可达 | `api-key` 可空（非空发 Bearer，兼容本地网关）；HTTP 200 取 `text` 返回 `strip()`；非 200 抛带状态码与服务端 message 的 `IllegalStateException`；覆写 3 参 `transcribe` 支持真正中止底层 HTTP |
| ASR | `DashScopeAsrEngine`（`StreamingAsrEngine`） | 百炼 OpenAI 兼容 `/compatible-mode/v1/chat/completions`，`input_audio` Data URI（`data:audio/wav;base64,...`）+ 顶层 `asr_options` | 否 | 需要外网可达百炼 | 非流式 `stream:false` 解析 `message.content`（兼容 String/List/内嵌 JSON 字符串）并覆写 3 参 `transcribe` 支持取消中止底层 HTTP；流式 `stream:true` 读 SSE `delta.content` 增量累计发 `partialTranscript` 快照，段末发 `finalTranscript`；Base64 编码后超 10MB 防御报错 |
| ASR | `QwenRealtimeAsrEngine`（`StreamingAsrEngine`） | **千问 WebSocket 实时 ASR**（默认 `qwen3-asr-flash-realtime`，`/api-ws/v1/realtime?model=...`），JDK `WebSocket` | 否 | 需要外网可达百炼 WS | `session.update`→`session.updated` 握手；PCM 自动重采样到 `sample-rate`（默认 16k）按 100ms 发 `input_audio_buffer.append`；`manual`（默认）每段发 `commit`（`turn_detection=null`），`server_vad` 用 `turn_detection` 服务端切句；partial 取 `text+stash`，final 取 `transcript`；支持 `StreamingAsrSession` 同 session 多轮复用（`close()` 释放连接） |
| ASR | `ParaformerWsAsrEngine`（`StreamingAsrEngine`） | **Paraformer / Fun-ASR 双工 WebSocket ASR**（`/api-ws/v1/inference`，`task:"asr", function:"recognition"`） | 否 | 需要外网可达百炼 WS | `run-task`（必带 `payload.input:{}`）→ 等 `task-started` → 发送 **二进制帧** PCM16（自动重采样）→ `finish-task` → 等 `task-finished`；`sentence_end` 映射 final/partial，`heartbeat` 忽略；可选 `realtime-pacing` 节流；支持 `StreamingAsrSession` 一条 WS 串行多任务复用（每轮新 `task_id`） |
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
   - **回合失败不拆会话与严格一次 `onResponseEnd`**：单回合 ASR/LLM/TTS 失败（含整回合超过 **60 秒**总超时）只结束当前回合，VAD 订阅保持，后续语音仍可继续；失败时**先**回调 `onTurnError(Throwable)`，若该回合已进入回答阶段（已触发过 `onResponseStart`）**再**触发一次 `onResponseEnd()`（`onResponseEnd` 每回答严格一次；ASR 尚未开始回答即失败时不触发 `onResponseEnd`）。正常完成、已开始回答后的打断/主动取消同样保证 `onResponseEnd` 严格一次。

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

- 路径：`/v1/realtime`（注意**无尾斜杠**）。单条文本消息上限 **15MB**（支持分片拼接，超出以 1009 `TOO_BIG_TO_PROCESS` 关闭）；缓冲上限按会话设置，不修改 Tomcat 全局 `ServerContainer` 默认配置。
- 开启条件（缺一不可）：
  - `tela.fati.realtime.enabled=true`；
  - `--spring.main.web-application-type=servlet`（或应用中本来就有 Spring MVC Web 环境）；
  - Spring 上下文中存在 `StreamingVadEngine`、`AsrEngine`、`StreamingLlmEngine`、`StreamingTtsEngine` 四个 Bean。
- 鉴权：当 `tela.fati.realtime.api-key` 非空时，WebSocket 握手请求头必须包含精确字符串 `Authorization: Bearer <api-key>`；不匹配则发送 `type="error"`（`code="invalid_api_key"`）并关闭连接。
- 音频协议格式：
  - 上行（客户端 -> 服务端）：**24kHz、单声道、PCM16 小端**音频，Base64 后放在 JSON `audio` 字段。服务端内部用 `AudioResampler` 把 **24kHz 重采样到 `ENGINE_RATE = 16000` Hz**（`RealtimeWebSocketHandler.ENGINE_RATE`）后送 VAD/ASR（重采样后端由 `tela.fati.codec.resample-backend` 决定）。因此接入自定义 `StreamingVadEngine` Bean 时请让其工作采样率为 16kHz（默认 `tela.fati.vad.sample-rate` 就是 16000）。
  - 下行（服务端 -> 客户端）：**24kHz、单声道、PCM16 小端**音频，Base64 编码在 `response.output_audio.delta` 的 `delta` 字段。如果配置的 TTS 不是原生 24kHz PCM16（例如 Edge TTS 是 MP3，或本地 VITS 是 44.1kHz），Handler 自动套一层 `new PcmTtsEngine(tts, 24000)` 解码+重采样成 24kHz PCM16。

### 客户端 -> 服务端事件

由 `RealtimeServerProtocol.parseClientEvent(String json)` 解析（纯函数；非法 JSON、未知 type 返回 `ClientEvent.Unknown(type)`，服务端回 `type="error"`（`code="unknown_event"`）事件并记录 debug 日志，**不抛异常、不断开连接**）：

| 客户端 `type` | 解析结果 | 服务端处理与响应 |
| --- | --- | --- |
| `session.update` | `ClientEvent.SessionUpdate(...)`（含 `instructions`/`voice` 及 `hasTurnDetection`/`turnDetection`/`hasTools`/`tools`/`hasToolChoice`/`toolChoice`） | 读取 `session.instructions` 与声音（`session.audio.output.voice` 或 `session.voice`）。`turn_detection` 同时支持 GA 路径 `session.audio.input.turn_detection` 与 beta 路径 `session.turn_detection`（显式 `null` 切手动模式，`{type:"server_vad"}` 或 `{type:"semantic_vad"}` 切服务端 VAD；**未提供该键则保持当前模式不变**）。回 `session.updated`（含生效快照）。工具列表非空时切到支持工具的 VAD 监听管线；手动模式下 `voice` 会作为 `voice` 选项透传给支持该选项的 TTS |
| `input_audio_buffer.append` | `ClientEvent.AudioAppend(byte[] pcm24k)` | `audio` Base64 解码（非法 Base64 返回 `Unknown`）。经重采样器从 24kHz 转到 16kHz（含奇数字节跨块对齐）：手动模式与 `commit`/`clear` 同一请求串行队列按 WS 帧到达顺序写入输入缓冲（累计上限 60 秒 16kHz PCM16，超出回 `error`（type `invalid_request_error`、code `input_audio_buffer_overflow`）并清空当前缓冲），服务端 VAD 模式喂给 VAD 管线 |
| `input_audio_buffer.commit` | `ClientEvent.InputAudioCommit` | 手动提交当前输入缓冲（串行在请求队列执行 ASR，保证后续 `response.create` 看到转写文本；提交后缓冲立即清空，不会重复识别）。空缓冲回 `error`（code `input_audio_buffer_empty`），不触发回复；非空回 `input_audio_buffer.committed` 与 `conversation.item.input_audio_transcription.completed` 并把文本加入会话上下文 |
| `input_audio_buffer.clear` | `ClientEvent.InputAudioClear` | 与 append/commit/response.create 按到达顺序在同一串行请求队列执行：严格清空本次 `clear` 之前写入的缓冲（不影响排在它之后追加的音频）并回 `input_audio_buffer.cleared` |
| `response.create` | `ClientEvent.ResponseCreate(responseOverrides)` | 主动触发一轮回复：读取已提交或经 `conversation.item.create` 加入的用户文本、已完成回答的 assistant 文本回复与工具上下文（也可取 `response.input` 文本项）。`response.instructions`/`tools`/`tool_choice` 覆盖会话级同名配置（单次生效）。上下文为空时报 `error`（code `no_input`）而不发 `response.created`。手动/工具回复总超时为 60 秒，超时回 `error`（type `pipeline_error`、code `response_timeout`）并以 `response.done(status="failed")` 结算（`response.done` 仍严格一次） |
| `conversation.item.create` | `ClientEvent.ConversationItemCreate(item, previousItemId)` | 支持 `item.type="message"`（提取 `content` 中的 `input_text`/`text` 文本：`role="user"`/`"assistant"` 入会话上下文，`role="system"` 并入会话 system 指令）、`item.type="function_call_output"`（`call_id`+`output` 作为 `role:"tool"` 消息加入 LLM 上下文）与 `function_call`；成功依次回 `conversation.item.added` 与 `conversation.item.done` 两个事件 |
| `response.cancel` | `ClientEvent.ResponseCancel()` | **立即在调用线程取消**当前进行中的回答（不进排队队列），级联取消 LLM 与当前 TTS 订阅，并严格只发一次 `response.done(status="cancelled")`。默认 VAD 模式下取消后重启干净的 VAD 监听流以继续后续对话 |
| 其它任何 `type` | `ClientEvent.Unknown(type)` | 记 debug 日志并回 `error`（code `unknown_event`），不抛异常、不断开连接 |

### 服务端 -> 客户端事件

均由 `RealtimeServerProtocol` 静态方法生成 JSON 文本帧（`id` 由 `newId(prefix)` 生成 `"<prefix>_<UUID去横线>"` 形式）：

| 事件 `type` | 字段 | 触发时机 |
| --- | --- | --- |
| `session.created` | `session: {id, object: "realtime.session", model}` | 连接建立成功 |
| `session.updated` | `session: {id, instructions?, turn_detection?, tools?, tool_choice?}` | 收到并处理 `session.update`（`turn_detection: null` 表示当前为手动模式） |
| `input_audio_buffer.committed` | `item_id`, `previous_item_id?` | 手动 `input_audio_buffer.commit` 缓冲非空并已受理 |
| `input_audio_buffer.cleared` | —（仅 `event_id`/`type`） | 收到 `input_audio_buffer.clear` 并清空缓冲 |
| `input_audio_buffer.speech_started` | — | 服务端 VAD 检出用户说话开始 |
| `input_audio_buffer.speech_stopped` | — | 服务端 VAD 检出语音段结束 |
| `conversation.item.added` / `conversation.item.done` | `item`（补 `id`、`object:"realtime.item"`、`status:"completed"`）、`previous_item_id?` | 收到 `conversation.item.create` 后依次发送这两个回执事件 |
| `conversation.item.input_audio_transcription.completed` | `item_id`, `transcript` | ASR 识别出一句用户文本（手动 commit 时 `item_id` 与同次 `committed` 一致） |
| `response.created` | `response: {id}` | 开始生成一条新回复（串行请求队列保证先于该回答其它事件发出） |
| `response.output_audio.delta` | `response_id`, `delta`（24kHz PCM16 base64） | 每块 TTS 合成 PCM 就绪时发送（GA 事件名；打断/取消后旧 generation 迟到音频被拦截不发出） |
| `response.output_item.added` / `response.output_item.done` | `response_id`, `output_index`, `item` | 工具调用回复输出项开始与完成（`item.type="function_call"`，`item` 含 `id`、`call_id`、`name`、`arguments`、`object:"realtime.item"`、`status`） |
| `response.function_call_arguments.delta` | `response_id`, `item_id`, `output_index`, `call_id`, `delta` | 工具参数增量事件（本实现聚合完整参数后作为一次 `delta` 发送） |
| `response.function_call_arguments.done` | `response_id`, `item_id`, `output_index`, `call_id`, `name`, `arguments` | 单次函数调用参数完整生成事件（官方 GA 字段全齐） |
| `response.done` | `response: {id, status, output?}`（`status` 为 `"completed"`/`"cancelled"`/`"failed"`；工具调用轮 `output` 携带 `function_call` 项列表） | 每条回复严格只发送一次 `response.done`（自动回合失败发 `"failed"`） |
| `error` | `error: {type, code, message}`（如 `invalid_request_error` / `server_error`） | 鉴权失败、空缓冲 commit、无上下文 `response.create`、`input_audio_buffer_overflow`、`response_timeout`、自动回合失败（type `pipeline_error`，随后补发对应 `response.done(status="failed")`）等上报，不因此断开连接 |

### 手动模式、多轮上下文与 function calling 说明

- **默认行为不变**：客户端不发 `session.update`（或不传 `turn_detection` 键）时，默认处于 `server_vad` 自动模式，仍走常驻 `VoicePipeline` 的 VAD -> ASR -> LLM -> TTS 自动切句与 barge-in 流程。
- **push-to-talk（按键说话）典型时序**：`session.update`（`turn_detection: null`） -> `input_audio_buffer.append`（若干） -> `input_audio_buffer.commit` -> 收到 `committed` + 转写 `completed` -> `response.create` -> 收到 `response.created` + 音频 delta + `response.done`。所有 commit 与 response.create 在同一个串行请求队列上依次执行，保证 `response.create` 一定读到前序 `commit` 已写入上下文的转写文本。
- **工具定义格式桥接**：OpenAI Realtime 的 function tool 是**扁平**结构 `{"type":"function","name":...,"description":...,"parameters":...}`，`tool_choice` 指定函数也是扁平 `{type:"function",name:...}`；而底层 `OpenAiLlmEngine`（Chat Completions）要求**嵌套**结构 `{"type":"function","function":{...}}` 与 `{type:"function",function:{name:...}}`。Handler 自动完成扁平 -> 嵌套转换（已含 `function` 键的嵌套格式原样透传），无需调用方手动转换。
- **工具闭环流程**：模型产出工具调用时（要求注入的 `StreamingLlmEngine` 发出 `ToolCallEvent`，当前 `OpenAiLlmEngine` 已支持）依次发 `response.output_item.added` -> `response.function_call_arguments.delta` -> `response.function_call_arguments.done` -> `response.output_item.done` -> `response.done`（`response.output` 含 `function_call` 项，同时把标准 assistant `tool_calls` 消息写入上下文）。客户端本地执行函数后回 `conversation.item.create`（`type:"function_call_output"`，`call_id`、`output`） -> 收到 `added`/`done` -> 再发 `response.create`，Handler 以 `prompt=null` + 含 `role:"tool"` 完整 `messages` 快照调 LLM 生成语音回复。
- **未识别事件与固定音频格式**：未知 `type` 回 `error(code="unknown_event")` 不断连；协议音频采样率固定 **24kHz 单声道 PCM16**（上行按 24kHz 入站重采样到 16kHz，下行统一归一化为 24kHz；暂不处理 G.711 `pcmu`/`pcma` 与非 24k 动态 `format` 切换）。

### 最小测试方式

启动示例服务端（Git Bash，在项目根目录）：

```bash
./mvnw -B -pl tela-fati-examples -am clean package
java --enable-native-access=ALL-UNNAMED \
  -jar tela-fati-examples/target/tela-fati-examples-1.0.0-rc1.jar \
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

实现开源硬件项目 xiaozhi-esp32 的 WebSocket 协议（依据官方 `docs/websocket.md` 与 `BinaryProtocol2`/`BinaryProtocol3` 源码定义），支持 **v1、v2、v3** 三种二进制帧格式，并可与内嵌 **MQTT + UDP（AES-128-CTR）** 传输桥同时或独立启用。编码全部走自研 C wrapper Opus 编解码，无需 `opus-java`。

语音对话状态机（`hello`/`listen`/`abort`/`goodbye`、manual/auto/realtime 三模式、唤醒词门控、`tts start`/`stop` 配对与 pacing 发送）已抽取为传输无关的 `XiaozhiSession`，WebSocket 适配器与 MQTT+UDP 网关复用同一实现。

### 启用与连接参数

- 路径：`/xiaozhi/v1/`（**末尾必须带 `/`**！WebSocket 客户端若连 `/xiaozhi/v1` 会因 Spring 路径匹配失败而 404）。
- 开启条件：`tela.fati.xiaozhi.enabled=true` + servlet Web 环境 + VAD/ASR/LLM/TTS 四引擎 Bean 齐备。
- 鉴权：当 `tela.fati.xiaozhi.api-key` 非空时，握手请求头 `Authorization` 必须等于 `"Bearer " + apiKey`。设备端通常用 `Authorization: Bearer <token>` 头配置服务端 token。
- 帧格式：
  - **文本帧**：UTF-8 JSON；
  - **二进制帧**：按当前会话协商的 `binaryVersion`（1/2/3）解析与封装：

    | 版本 | 头部布局 | 说明 |
    | --- | --- | --- |
    | v1（默认） | 无额外头（裸 Opus 包） | 整帧即一个 Opus 包 |
    | v2 | 16 字节大端头：`version:u16`、`type:u16`、`reserved:u32`、`timestamp:u32`、`payload_size:u32` + payload | `type` 0=Opus、1=UTF-8 JSON；`timestamp` 为毫秒媒体时间戳 |
    | v3 | 4 字节头：`type:u8`、`reserved:u8`、`payload_size:u16`（大端） + payload | `type` 0=Opus、1=JSON，无 timestamp（按 0 处理） |

  - **版本协商规则**：连接建立时先读握手头 `Protocol-Version`（`"2"`->2、`"3"`->3，其它/缺失为 1）；收到 `hello` 时若 JSON **显式包含 `version` 键**且值为 1/2/3 则用它覆盖，非法值回退 1；若 `hello` 不含 `version` 键则保留握手头版本。服务端 `hello` 响应固定带 `transport: "websocket"`，在版本不为 1 时额外带 `"version": <2或3>`。
  - **容错细节**：v2 解码器按偏移读 `type`/`timestamp`/`payload_size`，**不死磕头部 `version` 字段必须等于 2**（兼容官方 MQTT 网关桥接帧前 8 字节全 0 的写法）；帧长小于头长、`payload_size` 超出剩余字节（用 `long` 防溢出计算）、空帧或未知 `type` 一律静默忽略（debug 日志），**不抛异常、不断连**。`type=1` 的负载按 UTF-8 JSON 走与文本帧相同的 JSON 分发。下行 v2 的 `timestamp` 按已编码帧数乘以帧长毫秒递增。上行 Opus 解码失败只记 WARN 日志丢弃该帧，不断连。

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
| `goodbye` | `session_id`（可选） | `DeviceEvent.Goodbye`：服务端关闭当前语音会话与 WebSocket（`CloseStatus.NORMAL`）并释放 `EngineSessionGuard` |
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
| `ttsSentenceStart(sessionId, text)` | `{"type":"tts","session_id":"...","state":"sentence_start","text":"这一句文字"}` | 协议辅助方法已提供；当前会话状态机尚未在每句 TTS 开始时调用（rc1 已知限制） |
| `tts(sessionId, "stop")` | `{"type":"tts","session_id":"...","state":"stop"}` | 当前回复音频全部发完、被 `abort` 或被打断时发送 |
| `llm(sessionId, emotion)` | `{"type":"llm","session_id":"...","emotion":"happy","text":"😀"}` | 情绪表情消息：`beginResponse` 开始一轮新回复时按用户文本 `lastUserText` 经 `EmotionResolver`（默认关键词启发式）推断 `emotion`，`text` 字段由 `emojiOf` 映射表填充（`happy`→😀、`sad`→😢、`angry`→😠、`scared`→😨、`surprised`→😮、`sleepy`→😪、`loving`→😘、其它默认🙂） |

下行保证：
- 每轮新回复 `beginResponse` 都会取消上一轮的发送器（旧发送器通过 `aborted` AtomicBoolean 立刻停止发送剩余 PCM 队列并调用 `abortAndSendTtsStopOnce()`）；
- 一轮回复的 `tts start` 与 `tts stop` 配对（`stop` 由 `AtomicBoolean` 守卫严格只发一次）；
- 流结束时对最后一帧不足 `downlinkFrameDurationMs` 的 PCM 补零成整帧再编码成最后一个 Opus 包发出，保证尾音不丢。

### MQTT + UDP 传输桥（UDP 音频 + MQTT 控制）

由于官方固件 WebSocket 通道只接受 `transport: "websocket"`，UDP 音频不能挂在 `/xiaozhi/v1/` 上。项目通过 `tela-fati-mqtt` 模块提供独立的内嵌 MQTT + UDP 网关（默认 `tela.fati.xiaozhi.mqtt.enabled=false`）：
- 配置 `tela.fati.xiaozhi.mqtt.enabled=true` 且类路径含 `tela-fati-mqtt` 与 `tela-fati-local`（`PcmTtsEngine`）、四引擎 Bean 齐备时启动（**不要求** `tela.fati.xiaozhi.enabled=true`，两者独立可同开）；
- 设备在 MQTT 上发 `transport: "udp"` 的 `hello` 后，服务端回复 `udp: {server, port, encryption: "aes-128-ctr", key, nonce}`，音频走 16 字节头 AES-128-CTR UDP 包，JSON 控制经 MQTT 收发；
- 与 `/xiaozhi/v1/` 和 Realtime **共享 `EngineSessionGuard` 并发上限**，语音对话复用同一个 `XiaozhiSession` 状态机；
- 完整配置表、UDP 帧格式、鉴权优先级与 ESP32 NVS/外部 OTA 对接字段见 **[mqtt-and-xiaozhi-transports.md](mqtt-and-xiaozhi-transports.md)**。
