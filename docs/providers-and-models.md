# 供应商与模型接入指南

本文档是 Tela Fati 云端与本地扩展引擎的权威参考：覆盖 LLM / ASR / TTS 全部内置供应商、协议类型与预设别名、`tela.fati.providers` Map 注册表写法、Qwen / CosyVoice / Paraformer **WebSocket 实时语音协议**、阿里云百炼与火山豆包 HTTP/SSE 协议、Claude 原生 Messages 协议、标点恢复后处理，以及可直接复制的完整配置模板。

## 目录

- [设计原则与模块边界](#设计原则与模块边界)
- [Map 注册表配置与选用规则](#map-注册表配置与选用规则)
- [LLM 供应商与模型](#llm-供应商与模型)
- [ASR 供应商与模型（HTTP 与 WebSocket）](#asr-供应商与模型http-与-websocket)
- [TTS 供应商与模型（HTTP/SSE 与 WebSocket）](#tts-供应商与模型httpsse-与-websocket)
- [Embedding 供应商与模型](#embedding-供应商与模型)
- [标点恢复后处理](#标点恢复后处理)
- [完整可运行配置模板](#完整可运行配置模板)
- [Java 编程式直接使用](#java-编程式直接使用)
- [模型 ID、地域与配额时效性提醒](#模型-id地域与配额时效性提醒)
- [未包含项与后续路线](#未包含项与后续路线)
- [参考资料来源](#参考资料来源)

---

## 设计原则与模块边界

1. **零新增 Maven 依赖，零厂商 SDK**：所有云端协议客户端都在 `tela-fati-local` 中自研实现，只使用：
   - JDK `java.net.http.HttpClient`（HTTP 同步与 `BodyHandlers.ofInputStream()` SSE 流式读取）；
   - JDK `java.net.http.WebSocket`（`HttpClient.newWebSocketBuilder()`，原生支持文本帧、二进制帧、ping/pong、`abort()` 立即打断）；
   - 自研零依赖 JSON（`io.github.lincanyitse.telafati.json.Json`）；
   - 自研音频底座（`WavFile` 打包 WAV、`Mp3Decoder` + `libsoxr` 组成的 `PcmTtsEngine` 解码重采样、`AudioResampler` 上行 PCM 重采样）；
   - 本地已有的 `sherpa-onnx-jvm`（仅标点恢复 `OfflinePunctuation` 与本地 sherpa 引擎用到）。
2. **不引第三方库**：未引入 `openai-java`、`anthropic-java`、`dashscope-sdk-java`、`Java-WebSocket`、Jackson 或 Gson。`THIRD_PARTY_NOTICES.md` 第三方组件清单不变。
3. **生命周期与安全约定**：
   - 所有引擎实现 `TelaEngine`（`AutoCloseable`），`close()` 幂等并会中止进行中的 HTTP 流 / WebSocket 连接，`isRunning()` 反映关闭状态；
   - `Subscription.cancel()` 立即关闭底层响应流或 `ws.abort()`，并保证取消后不再向订阅者投递数据；`onError` / `onComplete` 严格至多触发一次；
   - **API Key 脱敏**：异常消息、日志、未知键告警绝不打印 `api-key` / `Authorization` / `x-api-key` 头的值；校验失败信息只指明配置路径（如 `tela.fati.providers.<name>.api-key`）。
4. **输出与协议端点无缝衔接**：服务端 Handler 内已有 `PcmTtsEngine.ensurePcm(tts, targetRate)`，因此 TTS 无论声明输出 `"pcm16"` 还是 `"mp3"`，都能直接驱动 `/v1/realtime`（24kHz PCM16）与 `/xiaozhi/v1/`（24kHz Opus），打断（barge-in）与取消链路完全复用。

---

## Map 注册表配置与选用规则

### 1. 基本结构

在 `application.yml`（或 `application.properties` / 环境变量）的 `tela.fati.providers` 下定义任意多个命名条目，每个条目**必须包含 `type`**（也可用同义键 `preset`）：

```yaml
tela:
  fati:
    providers:
      my-deepseek:                 # 自定义注册名（任意合法字符串）
        type: deepseek             # 协议类型或预设别名（大小写不敏感）
        api-key: ${DEEPSEEK_API_KEY:}
        model: deepseek-chat       # 可选：覆盖预设默认模型
    llm:
      provider: my-deepseek        # 填注册名即选用该条目
```

**选用优先级**（在 `TelaFatiAutoConfiguration` 中）：

1. 若 `tela.fati.{llm,asr,tts}.provider` 的值在 `tela.fati.providers` 下能找到同名键（先精确匹配，再忽略大小写匹配一次，兼容环境变量把键名转大写的情况），**优先使用该注册表条目**，交给 `ProviderEngineFactory` 创建引擎。
2. 未命中注册表时，回退到原有强类型行为（**100% 向后兼容**）：
   - `llm.provider`：`ollama`（默认，`OllamaLlmEngine`，读 `tela.fati.ollama.*`）、`openai`（`OpenAiLlmEngine`，读 `tela.fati.llm.base-url/api-key/model`）；其它未注册值启动直接报中文错，不静默建空 Bean。
   - `tts.provider`：`edge`（`EdgeTtsEngine`）或配置了非空 `tela.fati.tts.model-path`（`SherpaTtsEngine`）；默认 `local` 且未配 `model-path` 时**不创建 TTS Bean**。
   - `asr.provider`：配置了非空 `tela.fati.asr.model-dir` 时按 `offline`（`SherpaAsrEngine`）/ 其它（`SherpaStreamingAsrEngine`）装配；默认未配 `model-dir` 时**不创建 ASR Bean**。
3. 用户自定义 `@Bean` 仍最高优先：三个引擎 Bean 均带 `@ConditionalOnMissingBean(...)`，容器里已有对应 SPI Bean 时自动让位。

### 2. ASR / TTS 的 Bean 条件与注册表联动

ASR 和 TTS 不再用分散的多个 `@ConditionalOnProperty` Bean 方法，而是统一收敛到一个 `@Bean` 方法 + 自定义 `Condition`（`ProviderBeanConditions`，内部用 Spring Boot `Binder` 读 `Environment`）：

- **ASR Bean 创建条件**：`tela.fati.asr.model-dir` 非空 **或** `asr.provider` 命中 `providers` 注册表（且类路径有 `tela-fati-local`、容器尚无自定义 `AsrEngine`）。因此配置云端 ASR 时**无需再配 `asr.model-dir`**。
- **TTS Bean 创建条件**：`tts.provider` 为 `edge` **或** 命中 `providers` 注册表 **或** `tts.model-path` 非空。因此配置云端 TTS 时**无需再配 `tts.model-path`**。
- 自定义 `Condition` 保证：不满足条件时 Bean 方法根本不被调用，绝不产生 Spring `NullBean`；满足条件但参数有误时在启动阶段抛出带配置路径的中文 `IllegalArgumentException`。

### 3. 松散 Map 防错机制

| 机制 | 行为 | 说明 |
| --- | --- | --- |
| **键名分隔符/大小写归一化**（`ProviderSpec`） | 忽略 `-`、`_`、`.` 与大小写 | `base-url`、`baseUrl`、`base_url` 完全等价；`extra-body` 与 `extraBody` 等价 |
| **预设合并优先级** | 用户 `base-url`/`model` > 预设默认；用户 `extra-body` > 预设 `extra-body`（同名键覆盖） | 在 `extra-body` 中把某键显式设为 `null`（YAML 写 `key: null` 或 `~`）可**移除**预设默认注入的参数（例如移除 `enable_thinking`） |
| **未知键检查** | 默认输出 `WARNING` 日志（只打印键名，不打印值） | 帮助发现 `base-urrl` 之类的拼写错误 |
| **严格模式 `strict-keys`** | 设为 `true` 时，出现未知键直接在启动时报 `IllegalArgumentException` | 推荐团队协作或生产环境开启 |
| **受保护字段** | `extra-body` / `extra-input` 不允许覆盖消息列表与输入文本等核心字段 | 例如 LLM 的 `messages`/`stream`（Anthropic 还保护 `model`/`system`）、TTS 的 `input`/`text` |

### 4. 环境变量配置示例

Spring Boot 环境变量 relaxed binding 对内层 Map 键名同样生效（例如 `TELA_FATI_PROVIDERS_MY_TTS_API_KEY` 会变成内层键 `apikey` 或 `api-key`，`ProviderSpec` 都能识别）。推荐在 `.properties` 或 YAML 写 kebab-case；用环境变量写 Map 时也可借助双下划线 `__` 分隔嵌套层：

```bash
export TELA_FATI_PROVIDERS_QWEN_WS_TTS_TYPE=dashscope-realtime-tts
export TELA_FATI_PROVIDERS_QWEN_WS_TTS_API_KEY=sk-xxx
export TELA_FATI_PROVIDERS_QWEN_WS_TTS_VOICE=Cherry
export TELA_FATI_TTS_PROVIDER=qwen_ws_tts   # 或 qwen-ws-tts：Map 键含下划线时 provider 精确写同名键
```

> 提示：为避免环境变量把键名中的 `-` 规范化产生歧义，环境变量场景建议把 `providers` 下的注册名写成**纯字母数字或短横线**（例如 `qwentts`），并让 `TELA_FATI_TTS_PROVIDER` 的值与它一致。

---

## LLM 供应商与模型

所有 OpenAI 兼容预设底层统一使用 `OpenAiLlmEngine`（流式 SSE `/chat/completions`），Claude 原生使用 `AnthropicLlmEngine`（`/v1/messages`）。

### 1. `type` 与预设别名总表

| `type`（括号内为等价别名） | 实现类 | 默认 `base-url`（可覆盖） | 默认 `model`（可覆盖） | `api-key` | 预设默认 `extra-body` | 备注 |
| --- | --- | --- | --- | --- | --- | --- |
| `openai-llm` | `OpenAiLlmEngine` | **必填**（纯协议类型） | **必填** | 可空（本地网关） | 无 | 自定义 OpenAI 兼容服务（vLLM/LM Studio/Speaches 兼容网关等）首选；`api-key` 空时不发 `Authorization` 头 |
| `openai` | `OpenAiLlmEngine` | `https://api.openai.com` | `gpt-4o-mini` | 必填 | 无 | OpenAI 官方 |
| `deepseek` | `OpenAiLlmEngine` | `https://api.deepseek.com` | `deepseek-chat` | 必填 | 无 | 默认选非推理模型保证语音延迟；端点自动补全为 `/v1/chat/completions` |
| `qwen`（`dashscope`） | `OpenAiLlmEngine` | `https://dashscope.aliyuncs.com/compatible-mode/v1` | `qwen-flash` | 必填 | `{"enable_thinking": false}` | 阿里云百炼；默认关闭思考降低首字延迟（部分强制思考模型不支持该参数，见下文移除方法） |
| `moonshot`（`kimi`） | `OpenAiLlmEngine` | `https://api.moonshot.cn/v1` | `moonshot-v1-8k` | 必填 | 无 | 月之暗面 Moonshot；模型 ID 以控制台当前列表为准 |
| `zhipu`（`glm`） | `OpenAiLlmEngine` | `https://open.bigmodel.cn/api/paas/v4` | `glm-4-flash` | 必填 | `{"thinking":{"type":"disabled"}}` | 智谱开放平台；预设地址以 `/v4` 版本段结尾，自动直接补 `/chat/completions` 不会错拼 `/v1` |
| `volcengine-ark`（`ark`） | `OpenAiLlmEngine` | `https://ark.cn-beijing.volces.com/api/v3` | **必填**（不硬猜默认） | 必填 | 无 | 火山方舟；`model` 填推理接入点 `ep-...` 或模型 ID（未配时报中文提示） |
| `siliconflow` | `OpenAiLlmEngine` | `https://api.siliconflow.cn/v1` | `Qwen/Qwen2.5-7B-Instruct` | 必填 | 无 | 硅基流动；模型 ID 以平台模型广场为准 |
| `groq` | `OpenAiLlmEngine` | `https://api.groq.com/openai/v1` | `llama-3.1-8b-instant` | 必填 | 无 | Groq 高速推理；模型 ID 以 Groq 控制台当前列表为准 |
| `gemini` | `OpenAiLlmEngine` | `https://generativelanguage.googleapis.com/v1beta/openai` | `gemini-2.5-flash` | 必填 | 无 | Google Gemini 的 OpenAI 兼容端点（`/v1beta/openai` 结尾直接补 `/chat/completions`） |
| `ollama` | `OpenAiLlmEngine`（注册表内） | `http://localhost:11434` | `qwen2.5:7b` | 可空 | 无 | 注册表中的 `type: ollama` 走 OpenAI 兼容 `/v1` 接口；不配注册表时传统 `llm.provider=ollama` 仍用 `OllamaLlmEngine` |
| `vllm` | `OpenAiLlmEngine` | `http://localhost:8000/v1` | **必填** | 可空 | 无 | 本地自部署 vLLM 服务，`model` 填加载的模型 ID |
| `anthropic`（`claude`） | `AnthropicLlmEngine` | `https://api.anthropic.com` | `claude-haiku-5-5` | 必填（发 `x-api-key` 头） | 无 | Anthropic 原生 Messages API；可改 `model: claude-sonnet-5-6` 或 `claude-opus-5-6` |

### 2. LLM 支持的参数键

所有 LLM `type` 通用键：`type`（或 `preset`）、`base-url`、`api-key`、`model`、`max-tokens`（Anthropic 默认 4096；OpenAI 兼容未配置时不传由服务端决定）、`temperature`（配置后写入请求体顶层）、`timeout-seconds`（默认 600 秒）、`connect-timeout-seconds`（默认 10 秒）、`strict-keys`。HTTP 响应流读取另带 **60 秒无新数据空闲超时**兜底（防止 SSE 中途静默挂死，`request.timeout` 管不到响应体阶段）。

- **OpenAI 兼容专有键**：`extra-body`（Map 透传厂商私有参数）、`include-reasoning`（默认 `false`：忽略 `delta.reasoning_content` 只输出正文给 TTS；设为 `true` 会把推理增量也作为 `LlmDeltaEvent` 发出——**仅建议纯文本场景开启，语音流水线请勿开启以免把思考过程读出来**）。
- **Anthropic 专有说明**：
  - 请求头固定带 `x-api-key: <apiKey>`、`anthropic-version: 2023-06-01`；`max_tokens` 必填（默认 4096）。
  - `system` 放在请求体**顶层**（`options.system` 与历史 `role=system` 消息合并写入），`messages` 只含 `user` / `assistant` 角色。
  - `options` 支持 `prompt=null` 纯上下文续轮（`options.messages` 须含至少一条非空 `content` 的 `user`/`assistant` 消息；过滤后 `messages` 为空会立即抛 `IllegalArgumentException` 不发请求）。**仅支持纯文本上下文续轮**：`role:"tool"` 会被归一为 `user` 文本且不传 `tools`，不用于工具闭环。
  - 默认忽略 `thinking_delta`（语音场景只朗读正文 `text_delta`）。可通过 `extra-body` 配置官方思考/输出参数（如 `thinking` 或 `output_config`）；注意新一代模型（如 Opus 5.6 / Sonnet 5.6）强制自适应思考、不支持 `thinking: {type: "disabled"}` 和非默认 `temperature`，按需查阅 Anthropic 官方文档。

#### Java `options` 工具定义与多模态透传（`OpenAiLlmEngine`）

使用 `OpenAiLlmEngine.chatStream(prompt, options)`（或 Realtime `/v1/realtime` 桥接调用）时，`options` 支持以下编程式选项（核心结构不会被 `extraBody` 覆盖）：

| `options` 键 | 类型与含义 |
| --- | --- |
| `tools` | `List<Map<String, Object>>`：OpenAI Chat Completions 嵌套工具定义（`{"type":"function","function":{"name":...,"description":...,"parameters":{...}}}`），非空时写入请求顶层 `tools`；`extraBody` 中的 `tools` 不会覆盖它 |
| `tool_choice` | String（`"auto"`/`"none"`/`"required"`）或 Map，原样写入请求顶层 `tool_choice` |
| `images` | `List<?>`：元素支持 `http(s)://` URL、`data:` URI、本地图片文件路径（按扩展名识别 PNG/JPEG/GIF/WebP MIME 自动读文件转 `data:` Base64）或 `byte[]`（可用 `options.imageMime` 指定 MIME，默认 `image/jpeg`）。非空时本轮 user 消息 `content` 组装为多模态 `text` + `image_url` 数组；不传 `images` 时保持纯 String `content` 不变 |
| `messages` | 历史消息列表：`content` 支持多模态 `List` parts 原样透传；`role:"tool"`（`tool_call_id`/`content`）与 assistant 的 `tool_calls` 字段原样保留；若 `messages` 非空且 `prompt` 传 `null`，则不追加末尾 user 消息（用于工具结果已写入 `messages` 后的纯续轮） |

工具调用输出事件：
- 流式 SSE 中的 `delta.tool_calls` 按 `index` 聚合 `id`、`function.name` 与多片 `function.arguments`；在流结束（含 `finish_reason="tool_calls"`）后、`LlmDoneEvent` 之前，**按 `index` 升序为每个工具发一次完整的 `ToolCallEvent`**（`core.event.ToolCallEvent`，`EventType.TOOL_CALL`，含 `id()`/`name()`/`arguments()`/`index()`，`arguments` 为已拼接好的完整 JSON 字符串可直接 `Json.parseObject`）。
- `ToolCallEvent` **不实现 `TextEvent`**，因此 `StreamingLlmEngine.chat()` 默认只聚合文本不会把工具参数拼进正文；工具场景请消费 `chatStream` 事件流。`LlmDoneEvent.finishReason()` 透传服务端真实 `finish_reason`（工具轮通常为 `"tool_calls"`）。
- 本轮**仅 `OpenAiLlmEngine`** 实现了 `ToolCallEvent` 聚合发射与原生 `images` 组装；`AnthropicLlmEngine` / `OllamaLlmEngine` 未桥接 `ToolCallEvent`（其 `extraBody` 仍可透传自定义字段，但不会解析工具事件）。

URL 自动补全规则（`StreamingHttpSupport.resolveEndpoint`）：去尾部 `/`；已以资源后缀（`/chat/completions`、`/messages`、`/audio/transcriptions`、`/audio/speech`）结尾原样使用；最后一段是版本段（`v1`、`v3`、`v4`、`v1beta` 等）或 `openai` 时直接拼资源后缀；否则拼版本前缀（通常为 `/v1`）后再拼资源后缀。

---

## ASR 供应商与模型（HTTP 与 WebSocket）

`VoicePipeline` 调用 `AsrEngine.transcribe(SpeechSegment)` 逐句识别，因此**下列全部 ASR 类型均可直接接入 `VoicePipeline`**（实现 `StreamingAsrEngine` 的类型默认 `transcribe(SpeechSegment)` 会收集该段的定稿文本拼接返回）。

### 1. HTTP 转写与文本流式 ASR

| `type`（别名） | 实现类 | 协议与端点 | 默认 `base-url` | 默认 `model` | `api-key` | 专有参数键 |
| --- | --- | --- | --- | --- | --- | --- |
| `openai-asr` | `OpenAiAsrEngine` | multipart `POST /v1/audio/transcriptions`，`file` 为内存打包的 WAV，`response_format=json` | `https://api.openai.com` | `whisper-1` | 可空（非空才加 Bearer，兼容本地 Speaches/faster-whisper-server） | `language`、`prompt` |
| `groq-asr` | `OpenAiAsrEngine` | 同上（Groq 预设） | `https://api.groq.com/openai/v1` | `whisper-large-v3-turbo` | 必填 | `language`、`prompt` |
| `siliconflow-asr` | `OpenAiAsrEngine` | 同上（SiliconFlow 预设） | `https://api.siliconflow.cn/v1` | `FunAudioLLM/SenseVoiceSmall` | 必填 | `language`、`prompt` |
| `dashscope-asr`（`qwen3-asr-flash`） | `DashScopeAsrEngine`（同时实现 `StreamingAsrEngine`） | 百炼 OpenAI 兼容 `POST <base>/chat/completions`；`messages[0].content=[{"type":"input_audio","input_audio":{"data":"data:audio/wav;base64,..."}}]`，顶层 `asr_options:{language?, enable_itn}` | `https://dashscope.aliyuncs.com/compatible-mode/v1` | `qwen3-asr-flash` | 必填 | `language`、`enable-itn`（默认 `true`）、`extra-body`（不覆盖 `model`/`messages`/`stream`/`asr_options`） |

**阿里云 `dashscope-asr` 行为细节**：

- 非流式 `transcribe(SpeechSegment)` 用 `stream:false` 同步请求，取 `choices[0].message.content`（兼容字符串、`[{"text":...}]` 数组、字符串内嵌 JSON `{"text":...}` 三种防御解析）。
- `StreamingAsrEngine.transcribe(Publisher<SpeechSegment>)` 对每段用 `stream:true` SSE 读取：官方示例为 `fullContent += delta.content`（增量片段），客户端把累计文本作为 `PARTIAL_TRANSCRIPT` 快照发出，段末发一次 `FINAL_TRANSCRIPT`。
- 音频无需公网 OSS URL，本地 PCM 直接转 WAV Base64 Data URI；编码后超过官方 10MB 上限时给出中文报错提示先切短句。单段 `stream:false` 不携带 `stream_options`（官方禁止非流式携带该参数）。
- 这是“VAD 切句后上传整段音频、文本流式返回”，**不是边录边传**；真正的实时音频流式上行请用下面的 WebSocket ASR。
- **可取消/可限时重载 `transcribe(segment, timeout, cancelled)`**：`OpenAiAsrEngine`（含 `openai-asr`/`groq-asr`/`siliconflow-asr` 预设）与 `DashScopeAsrEngine` 已覆写，走 `HttpClient.sendAsync` 异步请求——`timeout` 到期或 `cancelled` 返回 `true` 时取消在途 exchange 立即关闭底层 HTTP 连接与响应流（抛 `IllegalStateException`），适合下游 barge-in/外护栏场景；请求前已 `cancelled` 直接抛异常不发请求。其它未覆写的 `AsrEngine` 默认委托旧 `transcribe(segment)`。旧 `transcribe(segment)` 仍走原 `timeout-seconds` 同步路径不变。

### 2. 千问 Qwen WebSocket 实时 ASR（`dashscope-realtime-asr`）

**专为 Qwen3-ASR 实时流式协议自研的 WebSocket 客户端**（JDK `HttpClient.newWebSocketBuilder()`，零第三方 WS 库）。

- `type`：`dashscope-realtime-asr`（别名：`qwen-asr-realtime`、`qwen3-asr-realtime`）
- 实现类：`QwenRealtimeAsrEngine`（`StreamingAsrEngine`）
- 默认地址：`wss://dashscope.aliyuncs.com/api-ws/v1/realtime?model=qwen3-asr-flash-realtime`
  - 北京地域默认域名 `wss://dashscope.aliyuncs.com`；新加坡地域改配 `base-url: wss://dashscope-intl.aliyuncs.com`；业务空间专属域名（如 `wss://<WorkspaceId>.cn-beijing.maas.aliyuncs.com`）也直接支持。填 `https://...` 会自动转为 `wss://...`。
- 鉴权与请求头：`Authorization: Bearer <api-key>`（必填）+ `OpenAI-Beta: realtime=v1`（官方示例推荐）+ 可选 `X-DashScope-WorkSpace`（配 `workspace-id`）。
- 会话握手：连接打开后发送 `session.update`，等待服务端 `session.updated` 确认后才发送音频（保证格式与 VAD 参数先生效）。

`session.update` 中的 `session` 配置字段：

```json
{
  "modalities": ["text"],
  "input_audio_format": "pcm",
  "sample_rate": 16000,
  "input_audio_transcription": { "language": "zh", "corpus": { "text": "可选上下文热词语料" } },
  "turn_detection": null
}
```

参数键（除 `COMMON_KEYS` 外）：

| 参数键 | 默认值 | 说明 |
| --- | --- | --- |
| `sample-rate` | `16000` | 上行采样率（官方支持 `16000`、`8000`；输入语音段若是其它采样率会自动用自研 `libsoxr` 重采样到此采样率） |
| `language` | 未设置（自动识别） | 语种代码（如 `zh`、`en`、`ja`、`yue` 等） |
| `corpus` | 未设置 | 上下文文本，写入 `input_audio_transcription.corpus.text`（官方上限 10,000 tokens） |
| `mode` | `manual` | `manual`：`turn_detection=null`（Manual 模式，适合外部 VAD 切句）；`server_vad`（或 `vad`）：启用服务端 VAD（也可写成 YAML 对象 `turn_detection` 通过 `extra-session` 覆盖） |
| `vad-threshold` | `0.2` | 仅 `server_vad` 模式：`turn_detection.threshold`（范围 -1~1） |
| `silence-duration-ms` | `800` | 仅 `server_vad` 模式：`turn_detection.silence_duration_ms`（范围 200~6000） |
| `workspace-id` | 未设置 | 非空发送 `X-DashScope-WorkSpace` 头 |
| `extra-session` / `extra-body` | 空 | 合并进 `session.update.session` 的额外官方字段 |
| `connect-timeout-seconds` | `10` | WS 连接与等待 `session.updated` 超时秒数 |
| `timeout-seconds` | `120` | 单次会话收尾（等待 `session.finished`）最长等待秒数 |

**事件映射与结束握手**：

- 上行：PCM16 按约 100ms 分片发 `input_audio_buffer.append`（`audio` 为 Base64）。`manual` 模式在每段发完后发 `input_audio_buffer.commit`（Manual 模式非 VAD 才允许发 commit）；上游结束时发 `session.finish`。
- 下行：
  - `conversation.item.input_audio_transcription.text`：取 **`text + stash`** 拼接作为当前句完整预览发 `TranscriptEvent.partialTranscript`（官方定义：`text` 为已确认前缀，`stash` 为待确认草稿后缀）；
  - `conversation.item.input_audio_transcription.completed`：取 `transcript` 发 `TranscriptEvent.finalTranscript`；
  - `session.finished`：正常结束 `onComplete()` 并发送 Close(1000) 断开连接；
  - `error`：解析 `error.code` / `error.message` 触发一次 `onError`。
- 三种调用方式都支持：
  - `transcribe(SpeechSegment)`：开一条短连接识别一段（供 `VoicePipeline` 直接调用，1 段 1 次 commit → 1 个 final）；
  - `transcribe(Publisher<SpeechSegment>)`：复用一条长连接连续识别上游多段语音（`manual` 每段 commit 输出各自 final，`server_vad` 由服务端自动切句输出 final），适合流式字幕/会议转写；
  - **`StreamingAsrSession`（`supportsStreamingSession()=true`）**：`openStreamingSession(listener[, onError])` 打开一次连接并只做一次 `session.update` 握手，保持 session 不提前 `session.finish`，可跨任意多句重复 `push`/`endSegment`（或 `pushSegment`）连续识别，`close()` 幂等释放 WS。适合每轮只拿到 `AsrEngine`、不方便构造上游 `Publisher` 流式生命周期的服务端会话场景。

### 3. Paraformer / Fun-ASR 双工 WebSocket ASR（`dashscope-ws-asr`）

- `type`：`dashscope-ws-asr`（别名：`paraformer-ws-asr`）
- 实现类：`ParaformerWsAsrEngine`（`StreamingAsrEngine`）
- 协议：DashScope 双工 WS（默认路径 `/api-ws/v1/inference`），JSON 控制帧 + **WebSocket 二进制帧上行音频**（非 Base64 JSON）。
- 默认模型：`paraformer-realtime-v2`；也可改配兼容 `Recognition` 双工协议的模型（如 `fun-asr-realtime`、`gummy-realtime-v2` 等，具体以官方模型列表为准）。
- 流程：发送 `run-task`（`header` 含 `action:"run-task"`、`task_id` 为 32 位 UUID hex、`streaming:"duplex"`；`payload` 含 `task_group:"audio"`、`task:"asr"`、`function:"recognition"`、`model`、`parameters` 与**必带的非空对象 `input:{}`**——缺少 `payload.input` 会被官方网关直接拒绝）→ 收 `task-started` → 持续发送二进制 PCM16 帧 → 上游结束发 `finish-task`（`payload.input={}`）→ 收齐结果收到 `task-finished` 后 `onComplete`。
- 参数键：`sample-rate`（默认 `16000`）、`language`（非空写 `parameters.language_hints`）、`realtime-pacing`（默认 `false`：尽快发送；`true` 按音频真实时长节流，适合文件模拟实时流）、`extra-parameters`（Map 合并进 `parameters`，可传 `semantic_punctuation_enabled`、`max_sentence_silence`、`disfluency_removal_enabled` 等官方参数；`format`/`sample_rate`/`language_hints` 由引擎保护一致）、`workspace-id`、`connect-timeout-seconds`（15）、`timeout-seconds`（120）。
- 结果映射：`payload.output.sentence` 若 `heartbeat=true` 忽略；`sentence_end=false` 发 `PARTIAL_TRANSCRIPT`，`sentence_end=true` 发 `FINAL_TRANSCRIPT`；`task-failed` 按 `header.error_code` / `header.error_message` 触发 `onError`。
- **`StreamingAsrSession`（`supportsStreamingSession()=true`）**：按 DashScope 官方串行多任务复用能力在**同一条 WS 连接**上跨轮识别——每轮切句用**新 `task_id`** 发 `run-task`，发 `finish-task` 后**等收到 `task-finished` 才开启下一轮**（严格串行不并发），无需每句重连握手。遵守官方连接约束：`task-failed` 后连接不可复用（会话立即关闭、pending future 异常完成并回调一次 `onError`）；`task-finished` 后空闲约 60s 服务端会自动断开空闲连接（`onClosed` 使 `isOpen()` 变 `false`）。因此每轮开始前建议检查 `session.isOpen()`，`false` 时重新 `openStreamingSession` 建会话。

---

## TTS 供应商与模型（HTTP/SSE 与 WebSocket）

所有 TTS 都实现 `StreamingTtsEngine`，`outputEncoding()` 只返回 `"pcm16"`（裸小端 16bit PCM）或 `"mp3"`，保证 `PcmTtsEngine.ensurePcm` 能够 100% 正确解码与重采样。

> **`synthesizeStream` 粒度与取消契约**：`Flow.Publisher<byte[]>` 的块粒度与首块延迟取决于底层模型与协议——非流式模型（或先整句生成再分块传输的服务端）可能整句完成后才回调一次 `onNext`，**HTTP chunked / SSE 分块传输不等于模型流式生成**。调用 `Subscription.cancel()` 时实现会尽快中止上游 HTTP/WS 读取：HTTP TTS（`openai-tts`、`dashscope-tts`、`volcengine-tts`）取消在途 `sendAsync` exchange 并关闭响应流（同时取消空闲看门狗定时器，等响应头阶段取消同样立即中止）；WS TTS（`dashscope-realtime-tts`、`dashscope-ws-tts`）立即 `ws.abort()` 断开连接；取消后不再发 `onNext`/`onComplete`/`onError`。

### 1. HTTP / SSE TTS

| `type`（别名） | 实现类 | 协议与端点 | 默认 `base-url` | 默认 `model` / 音色 | 输出编码与采样率 | `api-key` |
| --- | --- | --- | --- | --- | --- | --- |
| `openai-tts` | `OpenAiTtsEngine` | `POST <base>/audio/speech`（自动补 `/v1`），`{model,input,voice,response_format,instructions?,speed?}` | `https://api.openai.com` | `gpt-4o-mini-tts` / `alloy` | `response-format`：`mp3`（默认）-> `mp3`/24000；`pcm` -> `pcm16`/24000 | 默认 OpenAI 地址必填；显式自定义 `base-url`（本地网关）时可空 |
| `siliconflow-tts` | `OpenAiTtsEngine` | SiliconFlow `/v1/audio/speech` | `https://api.siliconflow.cn/v1` | `FunAudioLLM/CosyVoice2-0.5B` / **`voice` 必填** | `response-format`（默认 `mp3`） | 必填；`voice` 需填 `<model>:<音色>` 完整格式（如 `FunAudioLLM/CosyVoice2-0.5B:alex`） |
| `dashscope-tts`（`dashscope-http-tts`） | `DashScopeTtsEngine` | 阿里百炼 HTTP SSE（头 `X-DashScope-SSE: enable`），按模型自动选两个端点之一 | `https://dashscope.aliyuncs.com` | `qwen3-tts-flash` / `Cherry`（若 model 以 `cosyvoice` 开头则默认音色 `longanyang`） | **恒为 `pcm16` / 单声道**（Qwen3 系固定 24000；SpeechSynthesizer 系取 `sample-rate`） | 必填 |
| `volcengine-tts`（`volc-tts`、`doubao-tts`） | `VolcengineTtsEngine` | 火山豆包 V3 单向 HTTP SSE `/api/v3/tts/unidirectional/sse` | `https://openspeech.bytedance.com/api/v3/tts/unidirectional/sse`（或任何以 `/sse` 结尾的自定义完整 URL） | 模型由 `resource-id` 决定（默认 `seed-tts-2.0`）/ `speaker` 默认 `zh_female_vv_uranus_bigtts` | `format`：`mp3`（默认，官方推荐流式用 mp3/pcm）或 `pcm`（`pcm16`） | 二选一：`api-key`（发 `X-Api-Key`）或 `app-id`+`access-key`（发 `X-Api-App-Id`、`X-Api-Access-Key`） |

#### `dashscope-tts`（HTTP SSE 裸 PCM）参数与端点映射

- `qwen3-tts*` 模型（如 `qwen3-tts-flash`、`qwen3-tts-instruct-flash`）：默认走 `/api/v1/services/aigc/multimodal-generation/generation`。`input` 含 `text`、`voice`、`language_type`（`language-type` 配置，默认 `"Auto"`），可选 `instructions`（非空时放进 `input.instructions`，供 instruct 系使用）。官方中间帧 `output.audio.data` 是 **24kHz 单声道裸 PCM16** 的 Base64。
- 其它模型（`cosyvoice-*`、`qwen-audio-*` 等）：默认走 `/api/v1/services/audio/tts/SpeechSynthesizer`，`input` 含 `text`、`voice`、`format:"pcm"`、`sample_rate`（取 `sample-rate` 配置，默认 `24000`）。
- 通用参数键：`endpoint-path`（覆盖默认端点路径，支持以 `/` 开头路径或完整 `http(s)://` URL；若 `base-url` 末尾带 `/api/v1` 会自动去除避免重复拼接）、`extra-input`（合并进 `input` 的额外官方参数，`text` 字段受保护不会被覆盖）、`extra-body`（合并进请求体顶层，保护 `model` 与 `input`）、`language-type`、`sample-rate`、`instructions`。
- **尾帧 `url` 忽略策略**：最后一帧 `output.audio.data` 为空串、`output.audio.url` 给完整 `.wav` 下载链接——客户端**只拼接中间帧的 `audio.data` 裸 PCM 流，绝不二次下载 `url`**（避免重复流量与额外延迟）。非空文本却完全未收到任何音频字节时触发 `onError`；帧内出现非空错误 `code`（非 `0`/`200`）触发 `onError`。

#### `volcengine-tts`（火山 V3 HTTP SSE）参数与帧处理

- 请求体：`{"user":{"uid":"telafati"},"namespace":"BidirectionalTTS","req_params":{...}}`。`req_params` 默认含 `text`、`speaker`、`audio_params:{format, sample_rate}`；按非空合并 `voice_instruction`（`voice-instruction`）、`emotion`（`emotion`）、`speed_ratio`（`speed-ratio`）、`model`（`req-model`，复刻音色等场景）、`extra-body`（保护 `text`/`speaker`/`audio_params`）。
- 公共头：`X-Api-Resource-Id`（`resource-id` 默认 `seed-tts-2.0`）+ 每次请求唯一 `X-Api-Request-Id`（UUID）。
- 单次调用 `options` 可动态覆盖：`speaker`、`voice_instruction`（或 `voiceInstruction`）、`emotion`、`speed_ratio`（或 `speedRatio`）、`req_model`（或 `reqModel`）——便于上层按情感动态调整语气。
- SSE 帧处理规则（严格按官方 `event` 与 `code`）：
  - `code == 20000000` 或 `event: 152`：正常结束标记，`onComplete()`；
  - `event: 153` 或其它非零 `code`（非 0）：`onError`，消息携带 `event`、`code` 与 `message`；
  - `code == 0`（或 `event: 352`）：`data` 为非空字符串时 Base64 解码作为音频下发；`data` 为 `null`（如 `event: 351` 字幕帧）忽略，绝不混入音频；
  - `: ping` 等 SSE 注释/心跳行忽略。

### 2. 千问 Qwen WebSocket 实时 TTS（`dashscope-realtime-tts`）

**千问官方实时语音合成 WebSocket 协议（OpenAI Realtime 风格事件，模型 `qwen3-tts-flash-realtime` 等；注意该模型不能走 HTTP `/audio/speech` 调用，必须走 WebSocket）**。

- `type`：`dashscope-realtime-tts`（别名：`qwen-tts-realtime`、`qwen3-tts-realtime`）
- 实现类：`QwenRealtimeTtsEngine`（`StreamingTtsEngine`）
- 默认地址：`wss://dashscope.aliyuncs.com/api-ws/v1/realtime?model=qwen3-tts-flash-realtime`（新加坡改 `base-url: wss://dashscope-intl.aliyuncs.com`；`https://` 自动转 `wss://`）。
- 鉴权头：`Authorization: Bearer <api-key>` + 可选 `X-DashScope-WorkSpace`（`workspace-id`）。
- 会话模型：**每次 `synthesizeStream(text, options)` 建立一条独立 WS 连接**（与 `TelaFatiPipeline` 句级分句天然一一对应，不串句、无跨句状态残留；用户插话打断时 `cancel()` 直接 `ws.abort()` 立即断开）。

参数键：

| 参数键 | 默认值 | 写入 `session.update.session` 字段 / 说明 |
| --- | --- | --- |
| `voice` | `Cherry` | `voice`（单次调用 `options.voice` 可覆盖） |
| `mode` | `commit` | `mode`：`commit`（客户端显式 commit，单句最低延迟）或 `server_commit`（服务端自动分句；非空文本仍发一次 `commit` 强制立即合成） |
| `language-type` | `Auto` | `language_type`（如 `Auto`、`Chinese`、`English`、`Japanese` 等，也可 `options.language_type` 覆盖） |
| `response-format` | `pcm` | `response_format`：仅支持 `"pcm"`（输出 `pcm16`）或 `"mp3"`（输出 `mp3`） |
| `sample-rate` | `24000` | `sample_rate`（官方支持 `8000` / `16000` / `24000` / `48000`） |
| `instructions` | 未设置 | `instructions`（非空才发送；仅 instruct 模型如 `qwen3-tts-instruct-flash-realtime` 支持时配置） |
| `speech-rate` | 未设置 | `speech_rate`（0.5~2.0，语速倍率） |
| `pitch-rate` | 未设置 | `pitch_rate`（0.5~2.0，音调倍率） |
| `volume` | 未设置 | `volume`（0~100，默认服务端 50） |
| `extra-session` / `extra-body` | 空 | 合并进 `session` 的其它官方字段（如 `bit_rate`） |
| `workspace-id` | 未设置 | 非空发送 `X-DashScope-WorkSpace` 头 |
| `connect-timeout-seconds` | `15` | WS 连接与等待 `session.updated` 超时 |
| `timeout-seconds` | `120` | 单次合成会话整体超时 |

**完整事件时序（全部按官方原文核实）**：

1. 连接建立，服务端发 `session.created`（客户端忽略）。
2. 客户端发 `session.update`（每个客户端事件带唯一 `event_id: "event_<uuid>"`），等服务端回 `session.updated`。
3. 客户端用链式 `CompletableFuture` 依次严格按序发送：
   - `input_text_buffer.append`：`{"text": text}`
   - `input_text_buffer.commit`：`{"type":"input_text_buffer.commit"}`（`text` 非空白才发；官方规定空缓冲 commit 会返回 error）
   - `session.finish`：`{"type":"session.finish"}`（通知服务端不再发文本，服务端把剩余音频全部推完后发 `session.finished`）
4. 服务端推流：`response.created` → 多帧 `response.audio.delta`（客户端解码 **`delta`** 字段的 Base64 音频，裸 PCM 模式下做跨块偶数字节对齐后立即 `onNext` 下发，**边收边发**）→ `response.audio.done` → `response.done` → `session.finished`。
5. 客户端收到 `session.finished` 后发 `Close(1000)` 并回调一次 `onComplete()`；收到 `type: "error"`（`error.code` / `error.message`）、握手 401/403 或非 1000 异常关闭时回调一次 `onError`（绝不包含 API Key）。

### 3. CosyVoice 双工 WebSocket TTS（`dashscope-ws-tts`）

**适合使用 CosyVoice 系列模型（如 `cosyvoice-v3-flash`、`cosyvoice-v2`）并需要二进制帧音频流的场景**。

- `type`：`dashscope-ws-tts`（别名：`cosyvoice-ws-tts`）
- 实现类：`CosyVoiceWsTtsEngine`（`StreamingTtsEngine`）
- 默认地址：`wss://dashscope.aliyuncs.com/api-ws/v1/inference`（注意此协议模型名放在 `run-task` JSON 里，URL 不带 `?model=`；模型与音色系列需匹配，`cosyvoice-v3-flash` 默认音色 `longanyang`，`cosyvoice-v2` 常用 `longxiaochun_v2` 等请以官方音色表为准）。

参数键：`model`（默认 `cosyvoice-v3-flash`）、`voice`（默认 `longanyang`，`options.voice` 单次可覆盖）、`format`（默认 `pcm` 输出 `pcm16`；`mp3` 输出 `mp3`）、`sample-rate`（默认 `24000`；旧版模型如需 `22050` 可配置）、`volume`（默认 `50`）、`rate`（语速倍率默认 `1.0`）、`pitch`（音调倍率默认 `1.0`）、`enable-ssml`（默认 `false`；`true` 时 `text_type` 可经 `extra-parameters` 配 `SSML`，本客户端每条任务只发一条 `continue-task` 满足官方“开启 SSML 只允许一条文本”约束）、`extra-parameters`（合并进 `parameters`，如 `instruction` 等）、`workspace-id`、`connect-timeout-seconds`（15）、`timeout-seconds`（120）。

流程：连接打开后发送 `run-task`（`header.action="run-task"`、`task_id` 为 32 位 hex、`streaming="duplex"`；`payload` 含 `task_group:"audio"`、`task:"tts"`、`function:"SpeechSynthesizer"`、`model`、`parameters:{text_type:"PlainText", voice, format, sample_rate, volume, rate, pitch, enable_ssml, ...}`、`input:{}`）→ 收到 `task-started` 后严格串行链式发送一条 `continue-task`（`payload.input.text`）与 `finish-task`（`payload.input={}`）→ 服务端通过 **WebSocket 二进制帧**持续发送音频（`onBinary` 直接下发，PCM 模式做偶数字节对齐），TCP 与 JDK WebSocket 顺序保证所有音频二进制帧先于 `task-finished` 文本帧到达 → 收到 `task-finished` 完成并关闭连接；`task-failed`（`header.error_code` / `header.error_message`）触发 `onError`。

---

## Embedding 供应商与模型

Embedding 引擎实现 `io.github.lincanyitse.telafati.rag.EmbeddingEngine`（`tela-fati-rag` 零依赖 SPI），由 `ProviderEngineFactory.createEmbedding(ProviderSpec)` 按 `type`/`preset` 创建，供应商 `type` 清单以 `ProviderEngineFactory.embeddingTypes()` 为准。**本轮仅库层提供，未加 Spring Boot starter 自动装配与 `tela.fati.*` 配置项**（详见 [rag-and-embeddings.md](rag-and-embeddings.md)）。

| `type`（别名） | 实现类 | 协议与端点 | 默认 `base-url` | 默认 `model` | `api-key` | 专有参数键 |
| --- | --- | --- | --- | --- | --- | --- |
| `openai-embedding` | `OpenAiEmbeddingEngine` | OpenAI 兼容 `POST /v1/embeddings`，请求 `model`/`input`/`encoding_format:"float"`/可选 `dimensions`，响应 `data[].embedding` float 数组 | `https://api.openai.com` | `text-embedding-3-small` | 必填 | `dimensions`（仅 `>0` 下发）、`extra-body` |
| `ollama-embedding`（`ollama-embed`） | `OllamaEmbeddingEngine` | Ollama 原生 `POST /api/embed`（需 0.2.x+），请求 `model`/`input`，响应 `embeddings[][]` | `http://localhost:11434` | `nomic-embed-text`（可改 `bge-m3` 等） | 无需 | `model`（其余见通用键） |
| `dashscope-embedding`（`qwen-embedding`、`aliyun-embedding`） | `OpenAiEmbeddingEngine` | 百炼 OpenAI 兼容 `POST /embeddings` | `https://dashscope.aliyuncs.com/compatible-mode/v1` | `text-embedding-v4`（兼容 `text-embedding-v3`） | 必填 | `dimensions`、`extra-body` |
| `volcengine-embedding`（`ark-embedding`、`doubao-embedding`） | `OpenAiEmbeddingEngine` | 火山方舟 OpenAI 兼容 `POST /api/v3/embeddings` | `https://ark.cn-beijing.volces.com/api/v3` | 必填（模型 ID / 接入点 ID，如 `doubao-embedding-large-text-240915`） | 必填 | `dimensions`、`extra-body` |
| `hunyuan-embedding`（`tencent-embedding`） | `OpenAiEmbeddingEngine` | 腾讯混元 OpenAI 兼容 `POST /v1/embeddings` | `https://api.hunyuan.cloud.tencent.com/v1` | `hunyuan-embedding` | 必填 | `dimensions`、`extra-body` |

通用参数键（全部 Embedding 类型）：`type`/`preset`/`base-url`/`api-key`/`timeout-seconds`（默认 60）/`connect-timeout-seconds`/`strict-keys`/`model`/`dimensions`/`extra-body`。`dimensions` 仅在 `> 0` 时透传（仅部分模型支持，不支持时由服务端报错）；`extra-body` 合并进请求顶层且不覆盖 `model`/`input`/`encoding_format`/`dimensions`。`OpenAiEmbeddingEngine` 与 `OllamaEmbeddingEngine` 对空文本直接返回空向量不发请求；错误信息不含 Key/Authorization。

---

## 标点恢复后处理

云端 ASR（如 Groq Whisper、部分流式模型）或关闭 ITN 的识别结果常常没有标点，影响 `SentenceSplitter` 按句末标点切分。Tela Fati 提供两种接入方式：

### 1. 配置式自动包装（starter 自动装配）

```yaml
tela:
  fati:
    punctuation:
      enabled: true
      model-path: D:/models/sherpa-punctuation-ct-transformer/model.onnx
```

- 生效范围：仅包装 `TelaFatiAutoConfiguration` **自动装配出来的 `AsrEngine`**（本地或云端注册表 ASR 均可），即对 `VoicePipeline` 调用的整句 `transcribe(SpeechSegment)` 结果补标点。
- 底层实现：`SherpaPunctuationRestorer` 使用本地 sherpa jar（2.0.3）自带的 `OfflinePunctuation` + CT-Transformer ONNX 模型（CPU 单线程，`addPunctuation` 加锁串行调用，`close` 幂等释放 `release()`）。
- **优先级**：如果 Spring 容器里已经提供了唯一的自定义 `PunctuationRestorer` Bean，自动装配会优先使用该 Bean（此时 `model-path` 可留空，方便测试或替换其它标点模型）；未提供 Bean 且 `model-path` 为空时启动报中文配置错误。
- 文本为空白时直接返回原值不推理；补标点结果为空时回退原文本；`PunctuatingAsrEngine` 不会重复包装自身。
- 模型文件：CT-Transformer 标点模型来自 sherpa-onnx 官方预训练模型发布页（k2-fsa），属于本地推理模型，运行期零网络请求（首次下载需外网，不属于零模型单测范围）。

### 2. 编程式包装

```java
try (var restorer = new SherpaPunctuationRestorer("D:/models/punctuation/model.onnx");
     var rawAsr = new OpenAiAsrEngine("https://api.openai.com", apiKey, "whisper-1");
     var asr = new PunctuatingAsrEngine(rawAsr, restorer)) {
    String text = asr.transcribe(speechSegment); // 已补标点
}
```

> 注意：`PunctuatingAsrEngine.close()` 会连带关闭底层 `delegate` 与 `restorer`；若在外部同时声明 try-with-resources 重复关闭它们，由于各 `close()` 均幂等也是安全的。

---

## 完整可运行配置模板

下面是一份**全云端/WS 组合**（无需下载任何本地 VAD/ASR/TTS 模型文件，VAD 用零模型 `AdaptiveVadEngine`）即可同时启动 OpenAI Realtime 与 xiaozhi 双协议端点的 `application.yml` 示例。把 `llm.provider`、`asr.provider`、`tts.provider` 换成你需要的注册名即可自由组合。

### 组合 A：DeepSeek（LLM） + Qwen WebSocket 实时 ASR + Qwen WebSocket 实时 TTS

```yaml
spring:
  main:
    web-application-type: servlet

server:
  port: 8080

tela:
  fati:
    max-sessions: 2
    llm:
      provider: deepseek-main
    asr:
      provider: qwen-ws-asr
    tts:
      provider: qwen-ws-tts
    vad:
      provider: adaptive
      sample-rate: 16000

    providers:
      deepseek-main:
        type: deepseek
        api-key: ${DEEPSEEK_API_KEY:}
        model: deepseek-chat
        extra-body:
          temperature: 0.7
      qwen-ws-asr:
        type: dashscope-realtime-asr      # 也可写别名 qwen-asr-realtime
        api-key: ${DASHSCOPE_API_KEY:}
        model: qwen3-asr-flash-realtime
        mode: manual                      # 外部已有 AdaptiveVadEngine 切句，用 manual 精确对齐每段语音
        sample-rate: 16000
        language: zh
      qwen-ws-tts:
        type: dashscope-realtime-tts      # 也可写别名 qwen-tts-realtime
        api-key: ${DASHSCOPE_API_KEY:}
        model: qwen3-tts-flash-realtime
        voice: Cherry
        response-format: pcm              # 24kHz 裸 PCM16，零 MP3 解码延迟
        sample-rate: 24000
        language-type: Chinese
        mode: commit

    realtime:
      enabled: true
      api-key: ${REALTIME_SERVER_API_KEY:local-dev-secret}
    xiaozhi:
      enabled: true
      api-key: ${XIAOZHI_SERVER_API_KEY:}
```

> **外层 VAD 已用 VAD 切好完整 `SpeechSegment` 时的推荐配置（避免双层 VAD 互相截断）**：保持 **`mode: manual`**（当前默认，下发 `turn_detection: null`）即可。`vad-threshold`（默认 `0.2`）与 `silence-duration-ms`（默认 `800`）**只在 `mode: server_vad` 下生效**，`manual` 模式下不会发给服务端也不起作用，保持默认值即可（本引擎代码与工厂默认 `mode` 本来就是 `manual`，并非默认开启内层 VAD）。`manual` 下 `transcribe(SpeechSegment)` 或会话 `endSegment()` 每段发一次 `input_audio_buffer.commit`，服务端立即定稿返回 final，**不会额外等 `silence-duration-ms` 静音窗口**，也不会被内层 VAD 二次切句截断句尾；若外层已经做服务端 VAD 切句却叠加 `mode: server_vad`，两层 VAD 既会叠加静音判停延迟（多等 `silence-duration-ms`），也可能在内层阈值下提前触发 final 把一句拆成两段。只有不把切句交给外层 VAD、直接给 ASR 喂连续原始音频流时，才用 `mode: server_vad`（服务端 VAD 推荐 `vad-threshold: 0.2`、`silence-duration-ms: 400~800`；此时 `StreamingAsrSession.endSegment()` 不发 `commit`，只等待服务端下一次 `.completed`）。

### 组合 B：阿里 Qwen 全家桶（百炼 LLM + 百炼 HTTP ASR + CosyVoice WS TTS）+ 本地标点恢复

```yaml
tela:
  fati:
    llm:
      provider: ali-llm
    asr:
      provider: ali-http-asr
    tts:
      provider: ali-cosy-ws-tts
    punctuation:
      enabled: true
      model-path: ${PUNCTUATION_MODEL_PATH:}
    providers:
      ali-llm:
        type: qwen
        api-key: ${DASHSCOPE_API_KEY:}
        model: qwen-flash               # 预设自带 enable_thinking: false；强制思考模型可写 extra-body: {enable_thinking: null} 移除
        strict-keys: true
      ali-http-asr:
        type: dashscope-asr
        model: qwen3-asr-flash
        api-key: ${DASHSCOPE_API_KEY:}
        language: zh
        enable-itn: true
      ali-cosy-ws-tts:
        type: dashscope-ws-tts
        model: cosyvoice-v3-flash
        voice: longanyang
        format: pcm
        sample-rate: 24000
        api-key: ${DASHSCOPE_API_KEY:}
```

### 组合 C：OpenAI / Groq ASR + Claude 原生 LLM + 火山豆包 / OpenAI TTS

```yaml
tela:
  fati:
    llm:
      provider: claude-fast
    asr:
      provider: groq-whisper
    tts:
      provider: volc-doubao
    providers:
      claude-fast:
        type: anthropic                 # 或 claude
        model: claude-haiku-5-5
        max-tokens: 4096
        api-key: ${ANTHROPIC_API_KEY:}
      groq-whisper:
        type: groq-asr                  # 默认 whisper-large-v3-turbo
        api-key: ${GROQ_API_KEY:}
        language: zh
      volc-doubao:
        type: volcengine-tts            # 或 doubao-tts / volc-tts
        api-key: ${VOLC_TTS_API_KEY:}   # 新版控制台 API Key；旧版改用 app-id + access-key
        resource-id: seed-tts-2.0
        speaker: zh_female_vv_uranus_bigtts
        format: mp3                     # 交给协议端点或 PcmTtsEngine 用自研 MP3 解码自动转 PCM
        sample-rate: 24000
        voice-instruction: 说话自然亲切，语速适中
```

### 组合 D：OpenAI 生态多厂商 TTS / 自部署网关（OpenAI + SiliconFlow + 本地 Kokoro-FastAPI）

```yaml
tela:
  fati:
    tts:
      provider: local-kokoro
    providers:
      openai-tts-main:
        type: openai-tts
        api-key: ${OPENAI_API_KEY:}
        model: gpt-4o-mini-tts
        voice: alloy
        response-format: pcm            # 24kHz 裸 PCM，服务端无需 MP3 解码
        instructions: Speak clearly and warmly.
      siliconflow-tts:
        type: siliconflow-tts
        api-key: ${SILICONFLOW_API_KEY:}
        model: FunAudioLLM/CosyVoice2-0.5B
        voice: "FunAudioLLM/CosyVoice2-0.5B:alex"
      local-kokoro:
        type: openai-tts
        base-url: http://127.0.0.1:8880/v1   # 本地自部署 OpenAI 兼容 TTS 网关，无需 api-key
        model: kokoro
        voice: af_heart
        response-format: mp3
```

### 启动与验证（不需要本地模型的纯云端组合）

在 `tela-fati-examples` fat jar 中直接挂载 `application.yml`（或把配置作为 `--tela.fati.*` 启动参数传入）：

```bash
# 构建与打包（需先执行过 build-native 和 install-sherpa-onnx，仅用于编译期 jar 依赖，运行云端组合不加载本地模型）
./mvnw -B -ntp clean package -DskipTests

# 启动全云端语音服务端（environment 里先设好 DEEPSEEK_API_KEY 与 DASHSCOPE_API_KEY）
export DEEPSEEK_API_KEY=sk-your-deepseek-key
export DASHSCOPE_API_KEY=sk-your-dashscope-key
java --enable-native-access=ALL-UNNAMED \
  -jar tela-fati-examples/target/tela-fati-examples-1.0.0-rc1.jar \
  --spring.config.additional-location=file:./my-cloud-application.yml \
  --spring.main.web-application-type=servlet \
  --tela.fati.realtime.enabled=true
```

连接 `ws://127.0.0.1:8080/v1/realtime`（带 `Authorization: Bearer local-dev-secret` 头）或 `ws://127.0.0.1:8080/xiaozhi/v1/` 即可走完整的 VAD → 云端/WS ASR → 云端 LLM → WS TTS 全双工链路。

### 在演示 Runner 中选用注册供应商（不用开 Web 服务端）

`examples` 的演示 Runner 会读取 `tela.fati.providers`，直接把 `provider` 参数填成注册名即可：

```bash
# 1) LLM 演示：使用 providers.deepseek
java --enable-native-access=ALL-UNNAMED -jar tela-fati-examples.jar \
  --tela.fati.demo.llm=true \
  --tela.fati.providers.deepseek.type=deepseek \
  --tela.fati.providers.deepseek.api-key=${DEEPSEEK_API_KEY} \
  --tela.fati.demo.llm.provider=deepseek \
  --tela.fati.demo.prompt="用一句话介绍你自己"

# 2) VAD+ASR 演示：用千问 WebSocket 实时 ASR 识别本地 WAV 切出的每段语音
java --enable-native-access=ALL-UNNAMED -jar tela-fati-examples.jar \
  --tela.fati.demo.vad-asr=true \
  --tela.fati.demo.wav=/path/to/test.wav \
  --tela.fati.providers.qwen-ws-asr.type=dashscope-realtime-asr \
  --tela.fati.providers.qwen-ws-asr.api-key=${DASHSCOPE_API_KEY} \
  --tela.fati.demo.vad-asr.asr=qwen-ws-asr

# 3) Pipeline / Voice Chat：把 tts.provider 或 voice.tts 设为 providers 下的 TTS 注册名（如 qwen-ws-tts）
# 对应参数名分别为 --tela.fati.demo.tts.provider=<注册名> 与 --tela.fati.demo.voice.tts=<注册名>、--tela.fati.demo.voice.asr=<注册名>
```

---

## Java 编程式直接使用

不依赖 Spring 时可以直接 new 引擎或走 `ProviderSpec` + `ProviderEngineFactory`：

```java
import io.github.lincanyitse.telafati.config.ProviderSpec;
import io.github.lincanyitse.telafati.local.ProviderEngineFactory;

StreamingLlmEngine llm = ProviderEngineFactory.createLlm(
        new ProviderSpec("ds", Map.of("type", "deepseek", "api-key", apiKey)));

AsrEngine wsAsr = ProviderEngineFactory.createAsr(
        new ProviderSpec("qwenAsr", Map.of(
                "type", "dashscope-realtime-asr",
                "api-key", dashscopeKey,
                "mode", "server_vad")));

StreamingTtsEngine wsTts = ProviderEngineFactory.createTts(
        new ProviderSpec("qwenTts", Map.of(
                "type", "dashscope-realtime-tts",
                "api-key", dashscopeKey,
                "voice", "Cherry",
                "response-format", "pcm")));
```

WS 事件协议客户端同样支持单次 `options` 微调：
- `OpenAiTtsEngine`：`options` 支持 `voice`、`instructions`、`speed`。
- `VolcengineTtsEngine`：`options` 支持 `speaker`、`voice_instruction`/`voiceInstruction`、`emotion`、`speed_ratio`/`speedRatio`、`req_model`/`reqModel`。
- `QwenRealtimeTtsEngine`：`options` 支持 `voice`、`mode`、`language_type`/`languageType`、`speech_rate`/`speed`、`pitch_rate`、`instructions`（`sample-rate` 以构造器配置为准以保持 `outputSampleRate()` 元数据一致）。
- `CosyVoiceWsTtsEngine`：`options` 支持 `voice`。
- `OpenAiLlmEngine`：`options` 支持 `model`、`system`、`messages`、`temperature`、`max_tokens`、`extraBody`/`extra-body`、`includeReasoning`/`include_reasoning`；`AnthropicLlmEngine` 支持 `model`、`system`、`messages`、`temperature`、`max_tokens`、`extraBody`/`extra-body`。

---

## 模型 ID、地域与配额时效性提醒

1. **模型 ID 更新快，默认模型只作开箱起点**：`moonshot-v1-8k`、`Qwen/Qwen2.5-7B-Instruct`、`llama-3.1-8b-instant`、`gemini-2.5-flash`、`gpt-4o-mini-tts` 等默认模型名随厂商平台迭代可能调整或下线（例如 OpenAI 官方文档曾公告 `gpt-4o-mini-tts` 计划于 2027-01-06 退役）。**正式使用请以各厂商控制台/模型列表当前可用模型 ID 为准，显式配置 `model` 覆盖默认值**。
2. **Claude 模型 ID**：默认 `claude-haiku-5-5`（低延迟低单价，适合语音首轮响应）；可改 `claude-sonnet-5-6`、`claude-opus-5-6` 等。使用精确官方模型 ID 字符串，不要自拼日期后缀；不支持 `thinking: disabled` 的模型不要强行传该参数。
3. **阿里云百炼地域隔离与专属域名**：
   - 北京地域（`dashscope.aliyuncs.com`）、新加坡地域（`dashscope-intl.aliyuncs.com`）、弗吉尼亚等其它地域的 **API Key 不通用**，`base-url` 域名与 API Key 地域必须匹配，否则握手 401/403 或 HTTP 401。
   - 百炼推荐业务空间专属域名（如 `https://<WorkspaceId>.cn-beijing.maas.aliyuncs.com/...` 或 `wss://<WorkspaceId>.cn-beijing.maas.aliyuncs.com/...`），直接配置到 `base-url` 即可（WS 地址只配域名根会自动补默认 WS 路径，也支持通过 `workspace-id` 头发送 `X-DashScope-WorkSpace`）。
   - WebSocket 模型（如 `qwen3-tts-flash-realtime`、`qwen3-tts-instruct-flash-realtime`）只在特定地域开放 WS 接入，且**不能通过 HTTP `/audio/speech` 或 OpenAI 兼容 HTTP 接口调用**——请确认使用 `dashscope-realtime-tts`（或 `dashscope-ws-tts` 给 CosyVoice）。
4. **火山豆包语音参数配套**：
   - `resource-id`（默认 `seed-tts-2.0`）必须与音色 `speaker` 后缀体系匹配（例如 TTS 2.0 常用 `_uranus_bigtts` 结尾音色配合 `seed-tts-2.0`；1.0 音色资源 ID 不同，混用会报无权限/音色不存在错误码）。
   - `voice-instruction`（自然语言指令）与部分 `emotion` 标签仅特定模型版本/多情感音色支持，不支持的音色传了会被服务端返回参数错误码。
   - 新旧控制台鉴权不同：新版控制台「API Key 管理」创建的单 Key 配 `api-key`（发 `X-Api-Key`）；旧版控制台用应用 `app-id` + `access-key`。

---

## 未包含项与后续路线

以下能力**不在当前版本内**（明确列出防止误解）：

- **私有二进制 WebSocket 协议**：火山豆包双向 WS TTS/ASR（自定义二进制头 + 事件号状态机）、讯飞星火 HMAC 签名 WS（可用火山 V3 HTTP SSE 与阿里 Qwen WS 替代同等场景）。阿里系常用实时语音 WS 协议（Qwen Realtime WS 与 DashScope 双工 `run-task` WS）**已经支持**。
- **阿里云 Paraformer 异步录音文件转写（非实时）**：需公网可访问 `file_urls` 且走任务轮询（秒级~分钟级延迟），不适合 `VoicePipeline` 实时切句；请改用同步 `dashscope-asr`（`qwen3-asr-flash`）或实时 WS `dashscope-ws-asr`。
- **本地 VAD 与本地更多模型族**：如 Ten-VAD、本地 Paraformer/Whisper/Moonshine/Parakeet 多模型族、本地 Kokoro/Matcha TTS（本地 sherpa jar 2.0.3 已包含对应配置类，后续可按需扩展 `local` 适配器；当前本地已支持 Silero VAD / AdaptiveVad、SenseVoice、Zipformer、VITS、KWS）。
- **流式中间结果的标点恢复**：标点恢复只对 `AsrEngine.transcribe(SpeechSegment)` 完整句结果生效，不对跨句滚动的流式 partial 结果做重排。
- **`AnthropicLlmEngine` / `OllamaLlmEngine` 的原生 `ToolCallEvent` 桥接与 Anthropic 原生图像块转换**：工具事件与 `images` 多模态组装当前在 `OpenAiLlmEngine` 落地；Anthropic/Ollama 可继续使用文本对话与各自 `extraBody`。
- **MiniMax `/v1/t2a_v2` 等非 OpenAI/SSE 形状的私有 REST 协议**：如有 OpenAI 兼容桥接网关，可用 `type: openai-tts` / `openai-llm` 配 `base-url` 直接接入。
- **厂商托管知识库客户端（阿里云百炼知识库、火山知识库、腾讯云知识引擎等）与 HTTP Rerank 客户端（DashScope `gte-rerank`、Cohere/Jina `/v1/rerank`）**：本轮只在 `tela-fati-rag` 预留 `KnowledgeBase`/`Reranker` SPI 与本地混合重排（`HybridKnowledgeBase`/`WeightedReranker`），厂商私有检索/Rerank 客户端后续可按 SPI 接入。

---

## 参考资料来源

- OpenAI TTS `/audio/speech` 参数（`response_format`、`instructions`、`pcm`）：https://developers.openai.com/api/reference/resources/audio/subresources/speech/methods/create/
- Groq Speech-to-Text：https://console.groq.com/docs/speech-to-text
- SiliconFlow 语音转写 API：https://docs.siliconflow.cn/en/api-reference/audio/create-audio-transcriptions
- Anthropic Messages API（Claude 原生协议参考）：https://docs.claude.com/en/api/messages
- 火山引擎豆包语音 V3 HTTP Chunked / SSE 单向流式文档：https://docs.volcengine.com/docs/doubao-voice/http-chunked-sse-unidirectional-streaming-v3 与 https://www.volcengine.com/docs/6561/1598757
- 阿里云百炼 Qwen-ASR HTTP API（OpenAI 兼容 `input_audio` / `asr_options`）：https://www.alibabacloud.com/help/zh/model-studio/qwen-asr-api-reference
- 阿里云百炼 Qwen-ASR-Realtime WebSocket（`session.update`、`input_audio_buffer.append/commit`、`session.finish`、`text+stash`）：https://www.alibabacloud.com/help/en/model-studio/qwen-asr-realtime-interaction-process 、 https://www.alibabacloud.com/help/en/model-studio/qwen-asr-realtime-client-events 与 https://www.alibabacloud.com/help/en/model-studio/qwen-asr-realtime-server-events
- 阿里云百炼 Qwen-TTS 实时 WebSocket（接入流程、`session.update`、`response.audio.delta`、客户端/服务端事件）：https://www.alibabacloud.com/help/en/model-studio/interactive-process-of-qwen-tts-realtime-synthesis 、 https://www.alibabacloud.com/help/en/model-studio/qwen-tts-realtime-client-events 与 https://www.alibabacloud.com/help/en/model-studio/qwen-tts-realtime-server-events
- 阿里云百炼 CosyVoice WebSocket API（`/api-ws/v1/inference` 双工 `run-task`/`continue-task`/`finish-task` 与二进制音频帧）：https://www.alibabacloud.com/help/en/model-studio/cosyvoice-websocket-api 与 https://help.aliyun.com/zh/model-studio/cosyvoice-websocket-api
- 阿里云百炼 Paraformer 实时语音识别 WebSocket API：https://www.alibabacloud.com/help/en/model-studio/websocket-for-paraformer-real-time-service
- 阿里云百炼 Qwen3-TTS HTTP SSE 与非实时 TTS 用户指南：https://www.alibabacloud.com/help/zh/model-studio/qwen-tts-api 与 https://www.alibabacloud.com/help/zh/model-studio/non-realtime-tts-user-guide
- sherpa-onnx 预训练模型（CT-Transformer 标点模型）：https://k2-fsa.github.io/sherpa/onnx/pretrained_models/index.html
