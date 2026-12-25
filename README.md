<div align="center">

# Tela Fati

**基于自研 C Wrapper + JNA Direct Mapping 的语音编解码、实时语音流水线与双协议服务端**

从 Opus / MP3 / Speex / libsoxr 原生轮子，到 VAD / ASR / LLM / TTS 流水线与 WebSocket 协议端点，每一层都清晰可控、可替换、可独立测试。

[![Build](https://github.com/lincanyitse/Tela-Fati/actions/workflows/build.yml/badge.svg)](https://github.com/lincanyitse/Tela-Fati/actions/workflows/build.yml)
![Java](https://img.shields.io/badge/Java-21%2B-007396?logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.1.3-6DB33F?logo=springboot&logoColor=white)
![Native](https://img.shields.io/badge/Native-JNA%20Direct%20Mapping-orange)
![Wrapper](https://img.shields.io/badge/C%20Wrapper-tela__audio-blue)
![License](https://img.shields.io/badge/License-Apache--2.0-green)

</div>

> **Tela Fati** 是一个可组合、可独立替换引擎的 Java 语音工具集与服务端框架，支持 OpenAI Realtime 兼容协议与 xiaozhi-esp32 协议，内置 VAD / ASR / LLM / TTS 全链路 SPI、全双工打断流水线，以及完全自研的音频编解码与信号处理底座。
>
> **本版本说明**：当前 `main` 是 Tela Fati 的**自研原生内核重写主线**，直接替代早期基于 `opus-java` / `opus-java-natives` / `jlayer` 的实现。不再使用第三方 Java Opus 封装，而是自带 C 封装库 `tela_audio`（静态内嵌 libopus、libsoxr、Speex/SpeexDSP、libmp3lame 与 CC0 的 minimp3），通过 **JNA Direct Mapping** 暴露给 Java；上层 SPI 保持零第三方运行时依赖。Maven 坐标与根包名仍为 `io.github.lincanyitse`，`EdgeTtsToken` 令牌算法保持兼容。从旧版升级请看下方「[相比旧版的升级与迁移](#相比旧版的升级与迁移)」。

---

## 目录

- [特性一览](#特性一览)
- [架构概览](#架构概览)
- [相比旧版的升级与迁移](#相比旧版的升级与迁移)
- [支持矩阵](#支持矩阵)
- [快速开始](#快速开始)
- [Maven 依赖与 Java 调用示例](#maven-依赖与-java-调用示例)
- [Spring Boot 集成与配置](#spring-boot-集成与配置)
- [多供应商与模型接入](#多供应商与模型接入)
- [OpenAI Realtime 服务端](#openai-realtime-服务端)
- [xiaozhi-esp32 服务端](#xiaozhi-esp32-服务端)
- [本地模型目录](#本地模型目录)
- [示例程序一览](#示例程序一览)
- [目录结构](#目录结构)
- [质量门禁与工程规范](#质量门禁与工程规范)
- [文档导航](#文档导航)
- [常见问题与排障](#常见问题与排障)
- [路线图](#路线图)
- [许可证](#许可证)

---

## 特性一览

- **自研原生 C Wrapper（`tela_audio`）**
  - 单一共享库静态内嵌 **libopus 1.5.2**、**libsoxr 0.1.3**、**Speex 1.2.1 + SpeexDSP 1.2.1**、**libmp3lame 3.100** 与 **minimp3（CC0）**，只导出 **31 个 `ta_*` 符号**。
  - Windows DLL **零第三方 DLL 依赖**（不依赖 `opus.dll` / `libmp3lame.dll` 等，只依赖系统库），跨平台输出 `tela_audio.dll` / `libtela_audio.so` / `libtela_audio.dylib`。
  - **JNA Direct Mapping** 注册，启动即校验 `TA_ABI_VERSION` 与 Java `ABI_VERSION` 一致，防止版本错配导致 JVM 崩溃。
  - 供应链可复现：依赖版本只在根目录 `deps.env` 一处维护，下载包强制通过 `native/cmake/deps.sha256` 白名单校验。
- **全家桶音频能力，Java 一个依赖搞定**
  - **Opus**：编解码、PLC 丢包隐藏、FEC 前向纠错、VBR/复杂度/application 配置、lookahead 查询、Ogg Opus 自研封装与解封装（含 CRC 校验与 pre-skip 处理）。
  - **MP3**：LAME 编码（CBR/VBR、输出采样率转换、ID3v2 头获取、尾帧 flush）+ minimp3 **任意字节分片流式解码**（自研完整帧边界对齐，绝不因网络小切片丢帧）。
  - **Speex**：NB(8k) / WB(16k) / UWB(32k) 编解码、质量/VBR/ABR、可选 1 字节长度头、`SpeexHeader` 头包读取。
  - **重采样与预处理**：libsoxr / SpeexDSP 双后端采样率转换（支持流式 `process` + `flush` 排空尾部）；SpeexDSP 降噪 / AGC / 去混响 PCM 预处理。
  - **零模型内置 `AdaptiveVadEngine`**：能量（dB）+ 过零率 + 自适应噪声底 + 前导 pre-roll 缓冲 + 尾静音裁剪，无模型文件即可切句。
- **可组合的语音引擎与流水线**
  - VAD / ASR / LLM / TTS 全部基于 `Flow.Publisher`（JDK 标准响应式接口，无 Reactor 强绑定），接口模块零第三方运行时依赖。
  - **多供应商开箱即用（零厂商 SDK）**：`tela.fati.providers` Map 注册表 + 预设别名，覆盖 OpenAI/DeepSeek/Qwen/GLM/Kimi/火山方舟/SiliconFlow/Groq/Gemini/**Claude 原生** LLM，OpenAI/阿里 qwen3-asr-flash/千问与 Paraformer **WebSocket 实时 ASR**，OpenAI/SiliconFlow/阿里 qwen3-tts 与 CosyVoice/**千问实时 TTS WebSocket**/火山豆包 V3 TTS，以及本地 CT-Transformer 标点恢复（详见[多供应商与模型接入](#多供应商与模型接入)）。
  - `SentenceSplitter` 中文/英文智能分句（小数点保护、闭引号归属、纯标点句子过滤、超长软切），LLM 边生成边送 TTS。
  - `VoicePipeline` 支持**全双工 barge-in 打断**：新说话开始立即取消旧回复，通过“代际 token”丢弃迟到音频，回调严格保证 `onResponseEnd` 每次回答只触发一次。
  - `WakeWordGate` 唤醒词门控（接入 sherpa KWS），`EngineSessionGuard` 全局会话并发限制，`ChatSession` 历史截断与系统提示词。
- **RAG 检索底座（`tela-fati-rag`，零第三方依赖）**
  - `EmbeddingEngine` / `VectorStore` / `Reranker` / `KnowledgeBase` SPI；本地纯 Java 实现 `TextChunker`（复用 `SentenceSplitter` 按句切块 + overlap）、`KeywordIndex`（中文 bigram + 英文词 TF-IDF + 短语加权）、`InMemoryVectorStore`（余弦相似度）、`HybridKnowledgeBase`（向量 + 关键词加权/RRF 融合，任一路为空自动降级）、`WeightedReranker`。
  - 云端/本地 Embedding 引擎：OpenAI 兼容 `/v1/embeddings`（含阿里云百炼 `text-embedding-v4`、火山方舟、腾讯混元预设）与 Ollama 原生 `/api/embed`，经 `ProviderEngineFactory.createEmbedding` 构造（本轮仅库层，未加 starter 自动装配，详见 [docs/rag-and-embeddings.md](docs/rag-and-embeddings.md)）。
- **Spring Boot Starter 与双协议服务端**
  - 自动装配 + `@ConditionalOnMissingBean`（你的自定义 Bean 永远优先于默认实现），`tela.fati.*` 类型安全配置。
  - OpenAI Realtime 兼容端点 `/v1/realtime`（24kHz PCM 上下行，内置重采样与 MP3 TTS→PCM 归一化）。
  - xiaozhi-esp32 端点 `/xiaozhi/v1/`（支持 **v1 裸 Opus、v2 16 字节头、v3 4 字节头**二进制帧与 `Protocol-Version`/`hello.version` 协商、Opus 节奏发送、manual/auto/realtime 三种模式，Edge TTS 的 MP3 输出自动解码重采样编码为 Opus 下行），另提供可选的内嵌 **MQTT + UDP（AES-128-CTR）** 传输桥（`tela.fati.xiaozhi.mqtt`）。
  - **摆脱 `jlayer`**：用自研 MP3 解码器 + libsoxr 重采样器封装出 `PcmTtsEngine`，Edge TTS 等 MP3 输出的 TTS 也能直接驱动 PCM/Opus 协议端点。

---

## 架构概览

```mermaid
flowchart TB
    subgraph P["协议与接入层（starter / examples）"]
        RT["/v1/realtime<br/>OpenAI Realtime 兼容"]
        XZ["/xiaozhi/v1/<br/>xiaozhi-esp32 v1/v2/v3"]
        DEMO["示例 Runners"]
    end

    subgraph O["编排层（starter）"]
        VP["VoicePipeline<br/>全双工 barge-in / 代际隔离"]
        TP["TelaFatiPipeline<br/>SentenceSplitter 分句合成"]
        WX["ChatSession · WakeWordGate<br/>EmotionResolver · EngineSessionGuard"]
    end

    subgraph S["引擎 SPI（core / vad / asr / llm / tts）与 local 实现"]
        SPI["StreamingVadEngine · AsrEngine<br/>StreamingLlmEngine · StreamingTtsEngine"]
        L["tela-fati-local<br/>sherpa-onnx VAD/ASR/TTS/KWS<br/>OpenAI/DeepSeek/Qwen/Claude LLM<br/>云端与 WS ASR/TTS · 标点恢复"]
    end

    subgraph C["自研音频底座（codec）"]
        JC["Java 包装类（AutoCloseable）<br/>Opus · MP3 · Speex · Ogg · Resampler · Preprocess"]
        JNA["NativeAudio + TelaAudioLibrary<br/>JNA Direct Mapping + ABI 校验"]
    end

    subgraph N["原生动态库 tela_audio（C99）"]
        W["ta_api.c 统一状态机与分发（31 个 ta_* 导出）"]
        LIBS["libopus · libsoxr · Speex/SpeexDSP<br/>libmp3lame · minimp3(CC0)"]
        W --> LIBS
    end

    P --> O
    O --> S
    S --> C
    O --> C
    JC --> JNA --> W
```

更详细的分层原理、模块依赖规则与状态机图见 [docs/architecture.md](docs/architecture.md)。

### 模块概览（12 个 Maven 模块）

| 模块 | 职责一句话 | 第三方运行时依赖 |
| --- | --- | --- |
| `tela-fati-bom` | 统一管理全部模块与 sherpa / JNA 版本坐标 | —（仅 BOM） |
| `tela-fati-core` | `TelaEngine`、事件模型（含工具调用 `ToolCallEvent`）、PCM/WAV、麦克风/扬声器、`Flow` 工具、`SentenceSplitter`、自研 `Json` | **无** |
| `tela-fati-mqtt` | 自研纯 JDK MQTT 3.1.1 报文编解码、内嵌 Broker（认证/订阅/QoS/KeepAlive/遗嘱、内存持久会话与在途消息指数退避重试）与客户端（含持久会话重连重发） | **无** |
| `tela-fati-vad` | `VadEngine` / `StreamingVadEngine` / `KeywordSpotter` SPI + 零模型 `AdaptiveVadEngine` | **无**（依赖 `core`） |
| `tela-fati-asr` | `AsrEngine` / `StreamingAsrEngine` SPI | **无** |
| `tela-fati-llm` | `LlmEngine` / `StreamingLlmEngine` SPI | **无** |
| `tela-fati-tts` | `TtsEngine` / `StreamingTtsEngine` SPI | **无** |
| `tela-fati-rag` | `EmbeddingEngine` / `VectorStore` / `Reranker` / `KnowledgeBase` SPI + `TextChunker` / `KeywordIndex` / `InMemoryVectorStore` / `HybridKnowledgeBase` / `WeightedReranker` | **无**（依赖 `core`） |
| `tela-fati-codec` | 自研 `tela_audio` JNA 绑定与加载、Opus/MP3/Speex/Ogg/重采样/预处理 Java API | `core` + `jna` |
| `tela-fati-local` | sherpa-onnx 本地 VAD/ASR/TTS/KWS、多厂商云端与 WebSocket ASR/LLM/TTS、HTTP Embedding（OpenAI 兼容 / Ollama）、标点恢复、`PcmTtsEngine` | `codec` + `sherpa-onnx-jvm`（HTTP/WebSocket 用 JDK 内置 `HttpClient`/`WebSocket`，JSON 用自研 `Json`，**零厂商 SDK**） |
| `tela-fati-spring-boot-starter` | 自动装配、`VoicePipeline` / `TelaFatiPipeline`、Realtime 与 Xiaozhi（WebSocket 及可选 MQTT+UDP）端点 | Spring Boot、上述模块（`local`、`mqtt` 与 `websocket` 为 optional） |
| `tela-fati-examples` | 6 个演示 Runner 与可执行 fat jar | Spring Boot WebSocket |

---

## 相比旧版的升级与迁移

当前版本是对旧版 Tela Fati 代码线的**完整自研重写与替换**。下表对比重写前后的核心差异：

| 对比维度 | 旧版 Tela-Fati（重写前） | 当前版本（自研原生内核） |
| --- | --- | --- |
| Opus 原生实现 | 依赖 `opus-java` / `opus-java-natives` 平台包，部分架构/系统缺失或加载受限 | **自研 `tela_audio` C wrapper 内嵌 libopus 1.5.2**，JNA Direct Mapping 调用，JAR 内自解压加载并校验 ABI 版本 |
| MP3 处理 | 解码依赖 `jlayer`（仅解码） | **libmp3lame 3.100 编码 + minimp3 流式解码**（任意小分片不丢帧），并封装 `Mp3Encoder`/`Mp3Decoder`/`PcmTtsEngine` |
| Speex 与 SpeexDSP | 未提供完整 Speex 封装 | **Speex NB/WB/UWB 编解码 + SpeexDSP 降噪/AGC/去混响预处理 + SpeexDSP 重采样**全部内嵌支持 |
| PCM 重采样 | 依赖外部或 Java Sound 简单处理 | **libsoxr 0.1.3（高质量）+ SpeexDSP 双后端**，支持 `auto`/`soxr`/`speexdsp` 指定、流式 `process`/`flush` |
| Ogg 容器 | 外部或缺失 | **纯 Java `OggOpusWriter` / `OggOpusReader`**（CRC 校验、lacing 分包、pre-skip 精确写入与裁剪） |
| 编解码丢包恢复 | 基础 Opus 解码 | 提供 `decodePlc` / `decodeFec` 显式 PLC 与 FEC 接口，C 层支持完整 CTL 参数 |
| VAD 开箱即用性 | 依赖 Silero ONNX 模型 | **内置零模型 `AdaptiveVadEngine`**（无需下载任何模型即可切句），同时保留 Silero（`SherpaVadEngine`）适配 |
| LLM 流式取消 | 流式订阅取消难以中断底层 HTTP | `OpenAiLlmEngine`（`OllamaLlmEngine` 继承复用）基于 JDK `HttpClient` 输入流，`cancel()` **立即关闭流中止读取**；JSON 用自研解析器，不引 Jackson |
| TTS 输出与协议兼容 | MP3 TTS 输出常需外部解码库才能进 PCM 链路 | `PcmTtsEngine` 用**自研 MP3 解码 + libsoxr** 把 Edge TTS（MP3）自动转成任意目标采样率单声道 PCM，Realtime 与 Xiaozhi 都能直接用 Edge TTS |
| 语音打断（barge-in） | 半双工/打断逻辑较弱 | `VoicePipeline` **全双工代际 token 打断**：`SPEECH_START` 立即取消旧 LLM/TTS，迟到音频丢弃，`onResponseEnd` 严格一次 |
| 实时服务端 | 基础服务端雏形 | 完善 **OpenAI Realtime GA 形状协议子集** 与 **xiaozhi-esp32 v1 三模式（manual/auto/realtime 唤醒词门控）**，统一会话并发信号量、Bearer 鉴权 |
| 依赖克制 | 引入多个第三方运行时依赖 | `core`/`vad`/`asr`/`llm`/`tts` **零第三方运行时依赖**；`codec` 仅 `jna`；`local` 仅 `sherpa-onnx-jvm`；协议 JSON 统一自研 `Json` |
| 工程规范与构建 | 无统一格式化/静态门禁 | **Java 21 基线、Spotless（google-java-format AOSP）+ Checkstyle 绑定 `verify` 与 CI**、C 自有代码 `-Wall -Wextra -Werror` 零告警、SHA256 强制白名单、文档自动链接检查、三平台 CI |
| 原生库构建 | 依赖预编译二进制包 | 纯 CMake 静态构建（**免 autotools/perl/libtool**），w64devkit 一键脚本自动探测，`deps.env` 单一版本源，仅导出 `ta_*` 且无第三方 DLL 依赖 |

### 从旧版升级需要注意什么

这是一次**不兼容的架构级升级**，原有 `io.github.lincanyitse` 坐标与包名前缀保留，但 JDK 基线、原生库加载方式和部分内部 API 有变化。从旧版迁移时重点核对以下几点：

1. **JDK 与 Spring Boot 基线提升**：编译与运行要求 **JDK 21+**（`maven.compiler.release=21`）；`spring-boot-starter` 升级为 **Spring Boot 4.1.3**。直接 import 旧版内部 Spring/Jackson 类型的代码需按新接口调整（本项目自身协议 JSON 已统一走自研 `Json`）。
2. **原生库由 `opus-java-natives` 换成自研 `tela_audio`**：
   - 旧代码不再依赖 `opus-java` / `opus-java-natives` 或 `jlayer`；凡直接引用了这些包类型的业务代码，请改用 `tela-fati-codec` 的 `OpusEncoder` / `OpusDecoder` / `Mp3Encoder` / `Mp3Decoder`（均位于 `io.github.lincanyitse.telafati.codec` 包下，实现 `AutoCloseable`）。
   - 原生库加载顺序改为 `NativeAudio` 的五步查找（`-Dtela.audio.native.path` 指定外部库、向上查找 `native/build`、JAR 内 `/native/<platformId>/` 自解压等，详见[构建与打包文档](docs/build-and-packaging.md#nativeaudio-五步加载顺序)）。在源码工作区运行前，先执行一次 `bash scripts/build-native.sh` 或 `scripts/build-native.ps1` 生成 `native/build/` 下的动态库。
   - 运行 fat jar 或 IDE 启动时建议带上 `--enable-native-access=ALL-UNNAMED`（JNA 本地访问提示更干净）。若看到 ABI 不匹配报错，说明 C 库与 Java 版本不一致，重新执行 `scripts/build-native` 即可。
3. **自定义引擎实现类需适配新 SPI**：如果你实现过旧版的 VAD/ASR/LLM/TTS 接口，新 SPI 统一继承 `TelaEngine`（`name()` / `isRunning()` / `close()`），流式接口改为返回 JDK `Flow.Publisher`（LLM 输出 `LlmDeltaEvent` + `LlmDoneEvent` 事件流，TTS 输出 `byte[]` 音频块流）。无需 Reactor 依赖。自定义 Bean 放进 Spring 容器后依然优先于 starter 默认装配。
4. **服务端启用条件确认**：配置前缀保持 `tela.fati.*`，但请注意 starter 的默认 Bean 条件：开启 `/v1/realtime` 或 `/xiaozhi/v1/` 除了 `tela.fati.*.enabled=true` 外，还需要 `--spring.main.web-application-type=servlet`（示例 `application.yml` 默认是 `none`）、classpath 存在 `tela-fati-local`（Handler 的 PCM 归一化与唤醒词适配依赖它；缺失时两个端点自动装配会优雅跳过而不是报错）以及 VAD/ASR/LLM/TTS **四个引擎 Bean 齐备**——默认 VAD 和 Ollama LLM 会自动装配，而 **ASR 需配置 `tela.fati.asr.model-dir` 或把 `asr.provider` 指向 `tela.fati.providers` 注册表中的云端 ASR（也可自定义 `AsrEngine` Bean），TTS 需配置 `tela.fati.tts.provider=edge` 或 `tela.fati.tts.model-path` 或指向 `providers` 注册表中的 TTS**。WebSocket 路径分别是 `/v1/realtime`（无尾斜杠）和 `/xiaozhi/v1/`（有尾斜杠），鉴权为 `Authorization: Bearer <api-key>`。
5. **模型文件与 sherpa jar**：sherpa-onnx Java jar 不在 Maven Central，源码构建前需执行一次 `bash scripts/install-sherpa-onnx.sh auto` 或 `scripts/install-sherpa-onnx.ps1`。本地模型下载注意避开 Git LFS 指针文件（代码内置了 <1KB 指针跳过保护）。

---

## 支持矩阵

### 编解码与处理支持矩阵

| 能力 | Codec ID / 类 | 采样率 | 声道 | 流式 / 一次性 | 特色能力 |
| --- | --- | --- | --- | --- | --- |
| Opus 编码 | `OpusEncoder` (`TA_CODEC_OPUS`) | 8k / 12k / 16k / 24k / 48k | 1 / 2 | `encodeFrame` + `Flow.Publisher` 流式 | 2.5ms~60ms 帧长（builder `frameDurationMs` / `frameSamples`）、VOIP/AUDIO/LOWDELAY、复杂度、动态码率 |
| Opus 解码 | `OpusDecoder` | 8k / 12k / 16k / 24k / 48k | 1 / 2 | `decodePacket` + `Flow.Publisher` 流式 | `decodePlc`（丢包补偿）、`decodeFec`（前向纠错）、`OpusPacketInfo` 纯 Java TOC 时长解析 |
| MP3 编码 | `Mp3Encoder` (`TA_CODEC_MP3`) | 输入任意 LAME 支持率，`outSampleRate` 指定输出率 | 1 / 2 | `encode` + `flush` + `Flow.Publisher` 流式 | CBR / VBR(`vbrQuality` 0..9)、ID3v2 tag 头获取（默认不自动插入 tag） |
| MP3 解码 | `Mp3Decoder` | 自动识别码流（首帧后读取真实值） | 自动识别（1 / 2） | `decode` 任意分片 + `finish` | 完整帧对齐防小分片丢帧、自动跳过 ID3/垃圾头字节、可 `reset` 复用 |
| Speex 编码 | `SpeexEncoder` (`TA_CODEC_SPEEX`) | 8k(NB) / 16k(WB) / 32k(UWB) | 仅 1 | `encodeFrame` + `Flow.Publisher` 流式 | CBR quality 0..10 / VBR / ABR、编码前降噪/AGC、可选 1 字节长度头、`headerPacket()` |
| Speex 解码 | `SpeexDecoder` | 8k / 16k / 32k | 仅 1 | `decodePacket` + `Flow.Publisher` 流式 | 长度头安全剥离（首字节长度校验守卫） |
| 重采样 | `AudioResampler` | 任意正整数采样率（如 16k↔24k、24k↔48k、44.1k↔16k） | 1 / 2（不做混音） | 状态式 `process`+`flush` 或静态 `resample` | `AUTO` / `SOXR`（QQ~VHQ）/ `SPEEXDSP`（0..10） |
| PCM 预处理 | `PcmPreprocessor` (`TA_CODEC_PREPROCESS`) | 推荐 8k / 16k / 32k / 48k | 单声道流 | `process` 任意块 | SpeexDSP 降噪 / AGC / 去混响 / VAD 门控，支持运行时开关降噪 |
| Ogg 容器 | `OggOpusWriter` / `OggOpusReader` | 48k 时间基（`OpusHead` 记录输入采样率） | 1 / 2+（按写入声道数） | 流式 `writePacket` 或静态 `write` / `decodeToPcm` | 纯 Java 实现、页 CRC 校验、lacing 完整支持、解码自动处理 pre-skip 与输出重采样 |
| WAV 文件 | `WavFile`（纯 Java） | 任意 | 任意 | `read` / `write` | 读 PCM16 / PCM32 / float32、跳过奇数字节 chunk padding、混音单声道 |

### 引擎实现矩阵

| 环节 | 实现类 | 模块 | 离线 / 在线 | 需要模型文件 | 备注 |
| --- | --- | --- | --- | --- | --- |
| VAD | `AdaptiveVadEngine` | `tela-fati-vad` | 纯本地算法 | **不需要** | 默认 starter VAD，零模型切句 |
| VAD | `SherpaVadEngine` | `tela-fati-local` | 本地推理 | `silero_vad.onnx` | sherpa-onnx Silero VAD |
| ASR（离线） | `SherpaAsrEngine` | `tela-fati-local` | 本地推理 | SenseVoice `model*.onnx` + `tokens.txt` | SenseVoiceSmall 配置，自动语言与 ITN |
| ASR（流式） | `SherpaStreamingAsrEngine` | `tela-fati-local` | 本地推理 | `encoder*` / `decoder*` / `tokens.txt` | sherpa 流式 Zipformer 等模型目录 |
| 唤醒词 KWS | `SherpaKeywordSpotter` | `tela-fati-local` | 本地推理 | KWS 模型目录 + `keywords.txt` | 配合 `WakeWordGate` 做唤醒词门控 |
| LLM | `OllamaLlmEngine` | `tela-fati-local` | 连接 Ollama 服务（本地或远端） | 不需要（Ollama 侧拉模型） | OpenAI 兼容 `/v1/chat/completions` 客户端 |
| LLM | `OpenAiLlmEngine` | `tela-fati-local` | 在线/自建 OpenAI 兼容服务 | 不需要 | SSE 流式、`cancel()` 中断、`extraBody` 关思考；`options.tools`/`tool_choice` 工具透传与流式 `delta.tool_calls` 聚合成 `ToolCallEvent`，`options.images` 多模态图片透传 |
| LLM | `AnthropicLlmEngine` | `tela-fati-local` | Anthropic Claude 原生 | 不需要 | `/v1/messages` 原生 SSE（`x-api-key` + `anthropic-version`），`system` 顶层合并，忽略 `thinking_delta` 只发正文 |
| ASR | `OpenAiAsrEngine` | `tela-fati-local` | OpenAI / Groq / SiliconFlow / 自部署兼容网关 | 不需要 | `/v1/audio/transcriptions` multipart 上传内存 WAV（自研 `WavFile`），取 JSON `text` |
| ASR | `DashScopeAsrEngine` | `tela-fati-local` | 阿里云百炼 `qwen3-asr-flash` | 不需要 | OpenAI 兼容 `input_audio` Base64 WAV Data URI 直传（无需公网 OSS），非流式或 SSE 文本流式 |
| ASR | `QwenRealtimeAsrEngine` | `tela-fati-local` | **千问 WebSocket 实时 ASR**（`qwen3-asr-flash-realtime`） | 不需要 | `/api-ws/v1/realtime`（JDK WebSocket），支持 manual / `server_vad` 两种模式，partial=`text+stash`、final=`transcript` |
| ASR | `ParaformerWsAsrEngine` | `tela-fati-local` | **Paraformer / Fun-ASR 双工 WebSocket ASR** | 不需要 | `/api-ws/v1/inference`（`run-task` + 二进制音频帧上行 + `finish-task`），`sentence_end` 映射 final/partial |
| ASR 装饰器 | `PunctuatingAsrEngine` | `tela-fati-local` | 本地标点模型（sherpa CT-Transformer） | `model.onnx`（标点模型） | 包装任意 `AsrEngine` 为整句补标点，配 `tela.fati.punctuation.*` 自动启用 |
| TTS | `SherpaTtsEngine` | `tela-fati-local` | 本地推理 | VITS `model.onnx` + `tokens.txt`（可选 `lexicon.txt`） | 直接输出 PCM16 |
| TTS | `EdgeTtsEngine` | `tela-fati-local` | 在线（微软 Edge TTS） | 不需要 | 输出 24kHz MP3 流，长文自动分段 |
| TTS | `OpenAiTtsEngine` | `tela-fati-local` | OpenAI `/audio/speech`、SiliconFlow、自部署兼容网关 | 不需要 | `response-format=mp3`（默认）或 `pcm`（24kHz 裸 PCM16）；支持 `instructions` 语气指令 |
| TTS | `DashScopeTtsEngine` | `tela-fati-local` | 阿里云百炼 HTTP SSE（`qwen3-tts` / `cosyvoice` 等） | 不需要 | `X-DashScope-SSE` 流式裸 PCM16（忽略尾帧 URL 不重复下载），零解码低延迟 |
| TTS | `QwenRealtimeTtsEngine` | `tela-fati-local` | **千问 WebSocket 实时 TTS**（`qwen3-tts-flash-realtime`） | 不需要 | `/api-ws/v1/realtime`，`input_text_buffer.append/commit` + `session.finish` → `response.audio.delta` 24kHz PCM16 流式下发 |
| TTS | `CosyVoiceWsTtsEngine` | `tela-fati-local` | **CosyVoice 双工 WebSocket TTS** | 不需要 | `/api-ws/v1/inference`，`run-task`/`continue-task`/`finish-task` → 二进制音频帧，默认裸 PCM16 |
| TTS | `VolcengineTtsEngine` | `tela-fati-local` | 火山豆包 TTS V3 HTTP SSE（`seed-tts-2.0` 等） | 不需要 | 支持 `X-Api-Key` 或 `app-id`+`access-key`；`voice_instruction`/`emotion` 语气情感；帧码 `352`/`351`/`152`/`153` |
| TTS 适配器 | `PcmTtsEngine` | `tela-fati-local` | 取决于被包装 TTS | 不需要 | 把任意 TTS（含 MP3 输出）归一化为指定采样率 PCM16 |

> 全部云端/WS 供应商（含参数键、默认模型、协议帧说明、环境变量写法和 YAML 模板）详见 **[docs/providers-and-models.md](docs/providers-and-models.md)**。所有云端客户端均自研于 JDK `HttpClient`/`WebSocket` + 自研 `Json` + 自研 C 编解码之上，**未引入任何厂商 SDK、Jackson 或第三方 WebSocket 库**。

---

## 快速开始

### 环境要求

- **JDK 21 或更高版本**（本仓库按 Java 21 编译；本机用 JDK 25 也可以）。运行含 JNA 的程序时建议加 `--enable-native-access=ALL-UNNAMED`（测试已由 Surefire 自动加上）。
- **C 构建工具链**（首次构建原生库需要）：
  - **Windows**：推荐免安装、免 Visual Studio 的 [w64devkit](https://github.com/skeeto/w64devkit)（自带 `gcc`、`cmake`、`ninja`、`make`，解压到 `%USERPROFILE%\Softwares\w64devkit` 后脚本自动识别，无需手动配 PATH），也可使用 MSVC（Visual Studio 2022 C++ 工作负载）或 MinGW。设置环境变量 `W64DEVKIT_HOME` 可指定非默认位置。
  - **Linux**：`build-essential`（gcc/make）与 `cmake`（推荐另装 `ninja-build`）。
  - **macOS**：Xcode Command Line Tools（`xcode-select --install`）与 `cmake`。
- **Maven**：直接用仓库自带 Maven Wrapper `./mvnw`（Windows CMD/PowerShell 用 `mvnw.cmd`），无需本机预装 Maven。`only-script` 模式首次运行会从 Maven Central 下载 Maven 3.9.16。

> **只想用音频编解码（不想装 sherpa 和模型）？**
> `tela-fati-codec` 完全不依赖 `sherpa-onnx-jvm`！你可以只构建 `core` + `codec`（`-pl tela-fati-codec -am`），全程不需要下载任何 sherpa jar 或 AI 模型。完整 11 模块构建才需要执行下面第 2 步安装 sherpa jar（因为 `local` 模块编译依赖它）。

### 路径 A：5 分钟跑通纯音频编解码演示（零模型、零语音云服务、不需要 sherpa）

**Git Bash（Windows 装 Git 自带 / Linux / macOS）**：

```bash
# 1. 编译自研 C wrapper 并运行原生 C 测试 test_ta（版本由 deps.env 驱动，SHA256 强制校验）
bash scripts/build-native.sh

# 2. 只构建 BOM + core + codec 并执行 verify（会真实加载 native 跑 Opus/MP3/Speex/Ogg 等 JUnit 测试与代码规范门禁）
# Windows 下若 JAVA_HOME 未指向 JDK 21+，先 export JAVA_HOME='C:\path\to\jdk-21'
./mvnw -B -ntp -pl tela-fati-codec -am clean verify
```

这样无需安装任何 sherpa jar 或模型文件，就已经验证了自研 C wrapper 与 Java 绑定在你的机器上工作正常。如果想生成**6 组可播放/可检查的产物文件（`.wav` / `.opus` / `.mp3` / `.spxraw`）**，继续看**路径 B**（它多执行一步 sherpa jar 安装脚本，脚本只是把官方 jar 放进 `~/.m2`，**运行时编解码演示本身不加载任何 sherpa 模型、不联网**）。

### 路径 B：一键构建全工程 + 运行 6 类编解码产物演示（推荐体验路径）

**Git Bash（Windows / Linux / macOS）**：

```bash
# 1. 编译 C wrapper + 跑原生测试（自动产出 native/build/tela_audio.dll 或 .so/.dylib）
bash scripts/build-native.sh

# 2. 安装 sherpa-onnx 2.0.3 Java jar 到本地 ~/.m2（仅下载官方 Release jar，不下载模型）
bash scripts/install-sherpa-onnx.sh auto

# 3. 全量 verify（Java 21 编译 + 全部 JUnit 测试 + Spotless/Checkstyle 门禁 + fat jar 打包）
./mvnw -B clean verify

# 4. 运行零模型零网络的编解码全链路演示（把 fat jar 拷到任意目录运行都可以）
java --enable-native-access=ALL-UNNAMED \
  -jar tela-fati-examples/target/tela-fati-examples-1.0.0-rc1.jar \
  --tela.fati.demo.codec=true \
  --tela.fati.demo.codec.output-dir=./codec-demo-output
```

**Windows 纯 PowerShell（不用 Git Bash）**：

```powershell
# 1. 编译 C wrapper 并跑 test_ta
powershell -ExecutionPolicy Bypass -File .\scripts\build-native.ps1

# 2. 安装 sherpa-onnx jar 到本地 Maven 仓库
powershell -ExecutionPolicy Bypass -File .\scripts\install-sherpa-onnx.ps1

# 3. 全量构建、测试与门禁（请确认 JAVA_HOME 已指向 JDK 21+；mvnw.cmd 会自动使用它）
$env:JAVA_HOME = "C:\Program Files\Java\jdk-21"   # 按你的实际 JDK 路径修改
.\mvnw.cmd -B -ntp clean verify

# 4. 运行编解码演示
java --enable-native-access=ALL-UNNAMED `
  -jar tela-fati-examples\target\tela-fati-examples-1.0.0-rc1.jar `
  --tela.fati.demo.codec=true `
  --tela.fati.demo.codec.output-dir=.\codec-demo-output
```

运行成功后会看到类似日志，并在输出目录得到下列文件：

```text
tela_audio native 已加载: version=1.0.0 path=<你的 native 目录或临时解压目录>/tela_audio.dll platform=windows-x86_64
[1/6] WAV 原始写入: .../01-source.wav
[2/6] Opus 编码 + Ogg 封装 + 解封装解码: ...
[3/6] MP3 ...
...
```

| 生成文件 | 内容 | 验证点 |
| --- | --- | --- |
| `01-source.wav` | 16kHz 合成的类语音节律测试信号（原始 PCM16） | 基线波形，可直接用支持 WAV 的播放器打开 |
| `02-opus.opus` + `02-opus-roundtrip.wav` | 重采样到 48k 编码为 Opus 再写 Ogg 容器，再解 Ogg 解码回 16k | 验证 Opus + 自研 Ogg CRC/lacing/pre-skip 回路（`.opus` 可直接用 VLC 等播放） |
| `03-mp3.mp3` + `03-mp3-roundtrip.wav` | 16kHz 经 LAME CBR 48kbps 编码，再经 minimp3 分片流式解码 | `.mp3` 可直接播放；回读 WAV 确认解码采样率与声道正确 |
| `04-speex-wb.spxraw` + `04-speex-roundtrip.wav` | Speex WB（16k，开启降噪与 1 字节长度头）编码原始包流，以及解码回 PCM 的 WAV；日志同时打印 `SpeexHeader` 字节数 | 验证 Speex 编码载荷压缩比与长度头格式 |
| `05-resampled-24k.wav` | libsoxr 16k → 24k 重采样后的 PCM16 WAV | 日志打印输入/输出样本数比例（期望 1.5x） |
| `06-denoised.wav` | SpeexDSP 降噪后的 PCM16 WAV | 日志打印降噪前后 RMS 值变化 |

> 默认不添加 `demo` 参数直接启动 `tela-fati-examples.jar` 时，所有 `CommandLineRunner` 的 `@ConditionalOnProperty` 均为 `false`，不会执行任何演示（同时 `application.yml` 默认 `web-application-type: none` 会立即正常退出）。运行各演示的具体参数见下文「示例程序一览」。

### 在 IntelliJ IDEA 中开发

1. 先用 `bash scripts/build-native.sh`（或 `.\scripts\build-native.ps1`）把 `native/build/` 下的库编译出来，并在 Git Bash 运行一次 `scripts/install-sherpa-onnx.sh auto`。
2. IDEA 选择 **Open** 选中项目根目录导入 Maven 项目，Project SDK 选 JDK 21+（`.mvn/jvm.config` 已由 Maven 读取用于 Spotless；若只在 IDEA 内置 Maven 跑 Spotless 报模块访问错误，确认 VM Options 包含了 `.mvn/jvm.config` 的 `--add-exports/--add-opens`）。
3. 运行 JUnit 测试或 `TelaFatiExampleApplication` 时，Working directory 设为**项目根目录**（`$PROJECT_DIR$`），这样 `NativeAudio` 第 3 步会自动向上找到 `native/build/` 里的库；JRE 参数可加上 `--enable-native-access=ALL-UNNAMED`。

---

## Maven 依赖与 Java 调用示例

### 引入 BOM 与依赖

本仓库尚未发布到 Maven Central。你可以从 GitHub Releases 获取预编译产物，或拉取源码执行 `./mvnw install` 安装到本地仓库（坐标 `io.github.lincanyitse`，版本见根 `pom.xml`）：

- **GitHub Releases 预编译产物**：推送 `v*` 格式的 tag（如 `v1.0.0`）会自动触发 `release.yml`，在 **6 个原生架构 runner**（`windows-x86_64`、`windows-aarch64`、`linux-x86_64`、`linux-aarch64`、`osx-x86_64`、`osx-aarch64`）分别编译并实跑 `test_ta`，产出 6 个原生库 zip、6 个单平台完整 codec jar `tela-fati-codec-<tag>-<platformId>.jar`、1 个**全平台合一 uber-native jar** `tela-fati-codec-<tag>-all.jar`、全平台合一示例 fat jar `tela-fati-examples-<tag>-all.jar`、`SHA256SUMS.txt` 以及第三方许可证全文与 LGPL 组件（libsoxr/libmp3lame）对应源码归档（发布前在隔离环境实测加载通过后上传，详见[通过 Tag 自动发布 Releases](docs/build-and-packaging.md#通过-tag-自动发布-releases)）。
- **Maven `<classifier>` 坐标引用**：每个带平台后缀或 `-all` 的 Release codec jar 都是**完整 codec jar（含 Java 类 + 对应 native）**，下载后直接放 classpath 即可；若已发布/安装到 Maven 仓库，只需声明一条 `<classifier>all</classifier>`（全平台）或 `<classifier>linux-aarch64</classifier>` 等平台名的依赖即可，无需额外声明主 jar。
- **本地源码安装**：先执行 `scripts/build-native` 与 `scripts/install-sherpa-onnx`，再执行 `./mvnw -B clean install`（安装当前平台主 jar）。若手头已有 6 平台原生库目录 `<dist>/<platformId>/<lib>`，执行 `bash scripts/package-native-classifiers.sh <dist> --install` 即可把 6 个平台 classifier jar 与 `all` jar 一并装进本地仓库；不加 `--install` 则只在 `tela-fati-codec/target/` 下打包并做 `jar tf` 自检且不影响默认主 jar（详见[常见分发方案](docs/build-and-packaging.md#常见分发方案含-maven-classifier-与全平台-uber-jar)）。

在你的项目中通过 BOM 统一版本后引入：

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>io.github.lincanyitse</groupId>
            <artifactId>tela-fati-bom</artifactId>
            <version>1.0.0-rc1</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>
```

按需添加模块依赖：

```xml
<!-- 只要自研音频编解码 / 重采样 / 降噪（只需另配 core，不需 sherpa） -->
<dependency>
    <groupId>io.github.lincanyitse</groupId>
    <artifactId>tela-fati-codec</artifactId>
</dependency>

<!-- Spring Boot 语音助手与 WebSocket 协议端点 -->
<dependency>
    <groupId>io.github.lincanyitse</groupId>
    <artifactId>tela-fati-spring-boot-starter</artifactId>
</dependency>

<!-- 本地模型 / Ollama / OpenAI / Edge TTS 引擎实现（starter 中标记为 optional，按需显式引入） -->
<dependency>
    <groupId>io.github.lincanyitse</groupId>
    <artifactId>tela-fati-local</artifactId>
</dependency>
```

> 注意：`tela-fati-spring-boot-starter` 中 `tela-fati-local` 与 `spring-boot-starter-websocket` 声明为 `<optional>true</optional>`（方便只想用 SPI 或自定义引擎的用户不强制引入本地推理库与 Tomcat/WS）。如果你的应用要开箱使用默认的 `OllamaLlmEngine` / `EdgeTtsEngine` / `sherpa` 本地引擎或双协议 WebSocket 端点，请像上面一样**显式声明 `tela-fati-local` 依赖与 `spring-boot-starter-websocket`（或 `spring-boot-starter-web`）依赖**（`tela-fati-examples` 已帮你显式引入它们）。

### 编解码与处理代码速查

所有示例 PCM 均为 `byte[]`（16-bit 小端）。

#### Opus 编码 / 解码 / PLC / FEC

```java
import io.github.lincanyitse.telafati.codec.OpusDecoder;
import io.github.lincanyitse.telafati.codec.OpusEncoder;

byte[] pcm48kMono = ...; // 48kHz 单声道 PCM16，长度必须是 frameBytes() 的整数倍

try (OpusEncoder enc = new OpusEncoder(48000, 1, 32000, 20);   // 48k 单声道 32kbps 20ms 帧
     OpusDecoder dec = new OpusDecoder(48000, 1)) {
    int frameBytes = enc.frameBytes();                           // 960 * 1 * 2 = 1920 字节
    byte[] oneFrame = java.util.Arrays.copyOf(pcm48kMono, frameBytes);

    byte[] opusPacket = enc.encodeFrame(oneFrame);               // 编码一包
    byte[] pcmBack = dec.decodePacket(opusPacket);               // 正常解码 -> 1920 字节 PCM
    byte[] plcPcm = dec.decodePlc();                             // 模拟丢包 PLC（默认 20ms）
    byte[] nextPacket = enc.encodeFrame(oneFrame);
    byte[] fecPcm = dec.decodeFec(nextPacket);                   // 用下一包 FEC 恢复上一包

    // 流式处理任意分片 PCM 流（自动切整帧）
    var packets = enc.encode(io.github.lincanyitse.telafati.reactive.FlowPublishers.fromIterable(
            java.util.List.of(pcm48kMono)));
}
```

#### MP3 编码 / 解码

```java
import io.github.lincanyitse.telafati.codec.Mp3Decoder;
import io.github.lincanyitse.telafati.codec.Mp3Encoder;
import io.github.lincanyitse.telafati.codec.PcmAudio;

// 方式一：一行静态方法把任意字节流解码为 PCM + 真实采样率/声道
PcmAudio decoded = Mp3Decoder.decodeAll(mp3FileBytes);
byte[] pcm16 = decoded.pcm();
int sampleRate = decoded.sampleRate();
int channels = decoded.channels();

// 方式二：把一段 PCM16 编成完整 MP3
byte[] mp3Bytes = Mp3Encoder.encodeAll(pcm16, 16000, 1, 48000);  // 16k 单声道 48kbps CBR

// 方式三：流式分片处理（接收任意大小的网络分片）
try (Mp3Encoder enc = Mp3Encoder.builder(16000, 1).bitrate(48000).build();
     Mp3Decoder dec = new Mp3Decoder()) {
    java.io.ByteArrayOutputStream mp3Out = new java.io.ByteArrayOutputStream();
    mp3Out.writeBytes(enc.encode(firstPcmHalf));
    mp3Out.writeBytes(enc.encode(secondPcmHalf));
    mp3Out.writeBytes(enc.flush());

    byte[] fullMp3 = mp3Out.toByteArray();
    // 每次故意只喂 17 个字节，验证流式解码不丢帧（返回当前已解出的全部 PCM）
    java.io.ByteArrayOutputStream pcmOut = new java.io.ByteArrayOutputStream();
    for (int off = 0; off < fullMp3.length; off += 17) {
        int len = Math.min(17, fullMp3.length - off);
        pcmOut.writeBytes(dec.decode(java.util.Arrays.copyOfRange(fullMp3, off, off + len)));
    }
    pcmOut.writeBytes(dec.finish());
}
```

#### Speex、重采样、降噪与 Ogg

```java
import io.github.lincanyitse.telafati.codec.AudioResampler;
import io.github.lincanyitse.telafati.codec.OggOpusReader;
import io.github.lincanyitse.telafati.codec.OggOpusWriter;
import io.github.lincanyitse.telafati.codec.OpusEncoder;
import io.github.lincanyitse.telafati.codec.PcmAudio;
import io.github.lincanyitse.telafati.codec.PcmPreprocessor;
import io.github.lincanyitse.telafati.codec.SpeexDecoder;
import io.github.lincanyitse.telafati.codec.SpeexEncoder;

// 1) 重采样（静态一次性）
byte[] pcm48k = AudioResampler.resample(pcm16k, 16000, 48000); // 默认单声道

// 2) Speex WB 编码/解码（16k 单声道，20ms = 320 采样 = 640 字节一帧）
try (SpeexEncoder enc = SpeexEncoder.builder(16000).quality(8).build();
     SpeexDecoder dec = new SpeexDecoder(16000)) {
    byte[] pkt = enc.encodeFrame(java.util.Arrays.copyOf(pcm16k, enc.frameBytes()));
    byte[] back = dec.decodePacket(pkt);
}

// 3) 降噪预处理（输入不需要整帧对齐）
try (PcmPreprocessor pre = PcmPreprocessor.builder(16000).denoise(true).agc(false).build()) {
    byte[] cleaner = pre.process(noisyPcm16k);
}

// 4) Ogg Opus 文件封装与解封装（可直接播放）
byte[] opusFileBytes = ...;
PcmAudio fromOgg = OggOpusReader.decodeToPcm(opusFileBytes, 16000); // 自动去 preSkip 并转 16k
```

更完整的参数、重载与坑位说明见 [docs/codec-and-audio.md](docs/codec-and-audio.md) 与 [docs/native-codec-api.md](docs/native-codec-api.md)。

---

## Spring Boot 集成与配置

### 最小 `application.yml` 示例（纯在线/轻量对话：Ollama + Edge TTS + 零模型 VAD + SenseVoice ASR）

```yaml
spring:
  main:
    web-application-type: servlet   # 要开 WebSocket 服务端必须开启 servlet Web 环境

server:
  port: 8080

tela:
  fati:
    max-sessions: 1
    llm:
      provider: ollama              # ollama（默认，读 tela.fati.ollama.*）或 openai（读 tela.fati.llm.*）
    ollama:
      base-url: http://localhost:11434
      model: qwen2.5:7b
    tts:
      provider: edge                # edge 装配 EdgeTtsEngine（MP3 输出，协议端点自动转 PCM/Opus）
      voice: zh-CN-XiaoxiaoNeural
      rate: "+0%"
      pitch: "+0Hz"
      volume: "+0%"
    vad:
      provider: adaptive            # adaptive（零模型）或 silero（需配 vad.model-path）
      sample-rate: 16000
    asr:
      provider: offline             # offline（SenseVoice）或 streaming（流式 Zipformer）
      model-dir: ./models/sense-voice
    realtime:
      enabled: true
      api-key: my-realtime-secret   # 留空则不鉴权
    xiaozhi:
      enabled: true
      api-key:                      # 可选 Bearer token
```

### `tela.fati.*` 配置项完整参考

默认值均来自 `TelaFatiProperties.java`：

#### 全局与 LLM

| 属性 | 类型 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `tela.fati.max-sessions` | int | `1` | 全进程同时允许的实时语音会话上限（`EngineSessionGuard` 信号量，Realtime 与 Xiaozhi 共享） |
| `tela.fati.providers` | `Map<String, Map<String, Object>>` | 空 Map | **动态供应商注册表**：自定义键名下必填 `type`（或 `preset`）及 `api-key`/`model`/`voice` 等参数，再把 `llm/asr/tts.provider` 设为该键名即生效；参数键支持中划线/下划线/驼峰等价读取，默认未知键告警（可设 `strict-keys: true` 严格报错）。详见 [多供应商与模型接入](#多供应商与模型接入) |
| `tela.fati.punctuation.enabled` | boolean | `false` | 为自动装配的 ASR 包装 `PunctuatingAsrEngine` 补全整句标点（优先使用容器内唯一的自定义 `PunctuationRestorer` Bean） |
| `tela.fati.punctuation.model-path` | String | 未设置 | sherpa CT-Transformer 标点模型 `.onnx` 路径（`punctuation.enabled=true` 且未提供自定义 `PunctuationRestorer` Bean 时必填） |
| `tela.fati.llm.provider` | String | `ollama` | 优先查 `providers` 注册表同名条目；未命中时 `ollama`（默认）装配 `OllamaLlmEngine`，`openai` 装配 `OpenAiLlmEngine`，其余未知值启动直接报中文错（绝不注册 NullBean） |
| `tela.fati.llm.base-url` | String | 未设置（代码兜底 `https://api.openai.com`） | **仅 `provider=openai` 且未命中注册表时读取**；OpenAI 兼容服务根地址或完整 `/chat/completions` 地址 |
| `tela.fati.llm.api-key` | String | 未设置 | **仅 `provider=openai` 且未命中注册表时读取**；非空时以 `Authorization: Bearer <key>` 发送 |
| `tela.fati.llm.model` | String | 未设置（代码兜底 `gpt-4o-mini`） | **仅 `provider=openai` 且未命中注册表时读取**；模型名 |
| `tela.fati.ollama.base-url` | String | `http://localhost:11434` | `ollama` LLM 的地址（支持带不带 `/v1`） |
| `tela.fati.ollama.model` | String | `qwen2.5:7b` | Ollama 模型名 |

#### TTS

| 属性 | 类型 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `tela.fati.tts.provider` | String | `local` | 优先查 `providers` 注册表同名条目装配云端/WS TTS；未命中时 `edge` 装配 `EdgeTtsEngine`，非空 `tts.model-path` 装配 `SherpaTtsEngine`（自定义 `Condition` `TtsCondition` 保证不满足时不创建 Bean） |
| `tela.fati.tts.model-path` | String | 未设置 | 本地 VITS TTS 的 `.onnx` 模型路径（设置了此属性且容器中尚无 `StreamingTtsEngine` 时装配 `SherpaTtsEngine`） |
| `tela.fati.tts.tokens-path` | String | 未设置 | 本地 TTS 的 `tokens.txt` 路径（`SherpaTtsEngine` 必填非空） |
| `tela.fati.tts.lexicon-path` | String | 未设置 | 可选 lexicon 文件路径（不需要时留空，内部转 `""`） |
| `tela.fati.tts.voice` | String | `zh-CN-XiaoxiaoNeural` | Edge TTS 音色名 |
| `tela.fati.tts.rate` | String | `+0%` | Edge TTS 语速偏移（如 `+10%`、`-5%`） |
| `tela.fati.tts.pitch` | String | `+0Hz` | Edge TTS 音调偏移（如 `+2Hz`） |
| `tela.fati.tts.volume` | String | `+0%` | Edge TTS 音量偏移 |
| `tela.fati.tts.pcm-target-rate` | int | `24000` | 当前版本的预留配置属性：协议端点实际下行采样率由各自协议参数决定（Realtime 固定 24000、Xiaozhi 取 `codec.downlink-sample-rate`），直接使用 `PcmTtsEngine` 时由构造参数指定 |

#### VAD / ASR / 编解码参数 / 协议端点

| 属性 | 类型 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `tela.fati.vad.provider` | String | `adaptive` | `adaptive` 使用内置零模型 VAD；`silero`（或任何非 `adaptive` 值且 `model-path` 非空）使用 `SherpaVadEngine` |
| `tela.fati.vad.model-path` | String | 未设置 | `silero_vad.onnx` 文件路径（非空且 `provider` 非 `adaptive` 时启用 Silero） |
| `tela.fati.vad.sample-rate` | int | `16000` | VAD 工作采样率 Hz |
| `tela.fati.vad.window-ms` | int | `20` | 窗口毫秒（属性预留字段） |
| `tela.fati.vad.threshold` | float | `0.5` | 阈值（属性预留字段，供自定义 VAD Bean 使用） |
| `tela.fati.asr.provider` | String | `streaming` | 优先查 `providers` 注册表同名条目（命中即装配云端/WS ASR，**无需 `model-dir`**）；未命中时本地 `streaming`（Zipformer）/ `offline`（SenseVoice）需配合 `model-dir` |
| `tela.fati.asr.model-dir` | String | 未设置 | 本地 sherpa 模型目录；未命中注册表时，配置该属性才创建本地 `AsrEngine`（自定义 `Condition` `AsrCondition`） |
| `tela.fati.codec.uplink-sample-rate` | int | `16000` | Xiaozhi 上行 Opus 默认解码采样率（设备 `hello` 携带合法采样率时会自适应更新） |
| `tela.fati.codec.downlink-sample-rate` | int | `24000` | Xiaozhi 下行 Opus 编码采样率与服务端 `hello` 宣告采样率 |
| `tela.fati.codec.downlink-bitrate` | int | `24000` | Xiaozhi 下行 Opus 比特率 bps |
| `tela.fati.codec.downlink-frame-duration-ms` | int | `60` | Xiaozhi 下行 Opus 单帧时长 ms |
| `tela.fati.codec.pacing-ms` | int | `55` | Xiaozhi 下行 Opus 包发送节流间隔 ms |
| `tela.fati.codec.resample-backend` | String | `auto` | Realtime 上行重采样后端：`auto` / `soxr` / `speexdsp`（不区分大小写） |
| `tela.fati.realtime.enabled` | boolean | `false` | 设为 `true` 且四引擎 Bean 齐备、类路径有 WebSocket 时挂载 `/v1/realtime` |
| `tela.fati.realtime.api-key` | String | 未设置 | 非空时 Realtime 握手要求 `Authorization: Bearer <api-key>` |
| `tela.fati.xiaozhi.enabled` | boolean | `false` | 设为 `true` 且四引擎 Bean 齐备时挂载 `/xiaozhi/v1/` |
| `tela.fati.xiaozhi.api-key` | String | 未设置 | 非空时 Xiaozhi WebSocket 握手要求 `Authorization: Bearer <api-key>` |
| `tela.fati.xiaozhi.mqtt.enabled` | boolean | `false` | 开启内嵌 MQTT + UDP 传输桥（独立于 `xiaozhi.enabled`，需类路径含 `tela-fati-mqtt` 与 `tela-fati-local` 且四引擎齐备，与 WS 共享会话并发上限） |
| `tela.fati.xiaozhi.mqtt.bind-address` | String | `0.0.0.0` | MQTT TCP 与 UDP Socket 共同绑定地址 |
| `tela.fati.xiaozhi.mqtt.port` | int | `1883` | MQTT 3.1.1 TCP 监听端口（`0` 为随机端口） |
| `tela.fati.xiaozhi.mqtt.udp-port` | int | `8884` | UDP 音频监听端口（`0` 为随机端口） |
| `tela.fati.xiaozhi.mqtt.public-host` | String | 未设置 | 下发给设备的 `udp.server`；公网/NAT 部署建议显式配置，留空自动取该 MQTT 连接的服务端本地地址 |
| `tela.fati.xiaozhi.mqtt.username` / `.password` | String | 未设置 | 静态 MQTT 凭据（任一非空即强制常量时间比对校验；自定义 `MqttAuthenticator` Bean 优先于静态配置） |
| `tela.fati.xiaozhi.mqtt.reply-topic` | String | 未设置 | 下行 JSON 的 MQTT PUBLISH topic 模板（支持 `{clientId}`、`{mac}`），默认 `devices/p2p/<mac下划线>` |
| `tela.fati.wake-word.model-dir` | String | 未设置 | 唤醒词 KWS 模型目录（属性预留；也可自行声明 `WakeWordGate` / `KeywordSpotter` Bean） |
| `tela.fati.wake-word.keywords-file` | String | 未设置 | 自定义关键词列表文件路径 |
| `tela.fati.wake-word.session-timeout-seconds` | int | `30` | `WakeWordGate` 会话无活动超时秒数 |

> 自动装配 bean 总结：`VAD` 默认一定有（`AdaptiveVadEngine` 兜底）；`LLM` 默认有（`ollama`，或 `llm.provider` 指向注册表条目）；`TTS` 在 `tts.provider=edge`、`tts.model-path` 非空或 `tts.provider` 命中 `providers` 注册表时自动装配（默认 `local` 且无模型路径时不创建 TTS Bean）；`ASR` 在 `asr.model-dir` 非空或 `asr.provider` 命中 `providers` 注册表时自动装配。全部引擎 Bean 带 `@ConditionalOnMissingBean`，自定义 Bean 永远优先；配置参数有误时启动期抛出带中文指引的异常，绝不返回 `null` 注册成 NullBean。

### 编程式使用流水线

不依赖 Spring 也可以直接用：

```java
import io.github.lincanyitse.telafati.starter.TelaFatiPipeline;
import io.github.lincanyitse.telafati.local.OllamaLlmEngine;
import io.github.lincanyitse.telafati.local.PcmTtsEngine;
import io.github.lincanyitse.telafati.local.EdgeTtsEngine;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;

try (var llm = new OllamaLlmEngine("http://localhost:11434", "qwen2.5:7b");
     var tts = new PcmTtsEngine(new EdgeTtsEngine("zh-CN-XiaoxiaoNeural"), 24000)) {
    TelaFatiPipeline pipeline = new TelaFatiPipeline(llm, tts);
    java.util.List<byte[]> pcmChunks = FlowCollectors.collectList(pipeline.speak("用三句话介绍你自己。"));
    // pcmChunks 里全部是 24kHz 单声道 PCM16 字节块（Edge 的 MP3 已被自研解码器重采样）
}
```

---

## 多供应商与模型接入

除了传统的 `llm.provider=ollama|openai`、`tts.provider=edge|local`、`asr.provider=streaming|offline`，框架提供 **`tela.fati.providers.<name>` Map 注册表**：新增供应商或换模型只改 YAML，不用改 Java 属性类。**全部云端/WS 客户端均自研于 JDK 内置 `HttpClient` 与 `WebSocket` + 自研 `Json` + 自研 C 编解码之上，零厂商 SDK、零第三方 WS/JSON 库。**

支持的生态一览（完整参数键与协议帧细节见 **[docs/providers-and-models.md](docs/providers-and-models.md)**）：

- **LLM**：`openai` / `openai-llm`、`deepseek`、`qwen`（百炼，默认带 `enable_thinking: false` 关思考）、`moonshot`、`zhipu`（默认关 `thinking`）、`volcengine-ark`、`siliconflow`、`groq`、`gemini`、`ollama`、`vllm`，以及 **Anthropic Claude 原生** `anthropic`（`claude`）。OpenAI 兼容引擎统一支持 `extra-body` 透传私有参数与 `include-reasoning` 开关（语音默认忽略 `reasoning_content`）。
- **ASR**：OpenAI 兼容 multipart `openai-asr` / `groq-asr` / `siliconflow-asr`；阿里云 `dashscope-asr`（`qwen3-asr-flash` Base64 WAV 直传，支持 SSE 文本流式）；**千问 WebSocket 实时 ASR** `dashscope-realtime-asr`（`qwen3-asr-flash-realtime`，`manual` 外部 VAD 模式 / `server_vad` 服务端 VAD 模式）；**Paraformer 双工 WebSocket ASR** `dashscope-ws-asr`（`paraformer-realtime-v2`，二进制帧音频上行）。HTTP ASR 支持可取消限时 `transcribe` 重载，两个 WS ASR 支持 `StreamingAsrSession` 长连接多轮复用（详见 [SPI 契约](docs/voice-pipeline-and-protocols.md#引擎-spi-契约)）。
- **TTS**：OpenAI 兼容 `openai-tts`（支持 `instructions` 语气、`pcm`/`mp3`）/ `siliconflow-tts`；阿里云百炼 HTTP SSE `dashscope-tts`（`qwen3-tts` 与 `cosyvoice`/`qwen-audio` 两类端点，裸 PCM16 输出，忽略尾帧 URL）；**千问 WebSocket 实时 TTS** `dashscope-realtime-tts`（`qwen3-tts-flash-realtime`，`response.audio.delta` 24kHz PCM16 流式下发）；**CosyVoice 双工 WebSocket TTS** `dashscope-ws-tts`（二进制音频帧）；火山豆包 V3 HTTP SSE `volcengine-tts`（`seed-tts-2.0`，`voice_instruction`/`emotion`）。
- **标点恢复后处理**：`tela.fati.punctuation.*` 使用 sherpa CT-Transformer（`OfflinePunctuation`）包装自动装配的 ASR 整句结果，改善 `SentenceSplitter` 分句。

### 一分钟组合示例：DeepSeek + 千问 WS 实时 ASR + 千问 WS 实时 TTS（零本地模型文件）

```yaml
spring:
  main:
    web-application-type: servlet

tela:
  fati:
    llm:
      provider: ds
    asr:
      provider: qwen-ws-asr
    tts:
      provider: qwen-ws-tts
    providers:
      ds:
        type: deepseek
        api-key: ${DEEPSEEK_API_KEY:}
      qwen-ws-asr:
        type: dashscope-realtime-asr   # 千问 WebSocket 实时 ASR
        api-key: ${DASHSCOPE_API_KEY:}
        mode: manual                   # 配合外部 AdaptiveVadEngine 切句，避免双 VAD 重复等待
        language: zh
      qwen-ws-tts:
        type: dashscope-realtime-tts   # 千问 WebSocket 实时 TTS（24kHz 裸 PCM 流）
        api-key: ${DASHSCOPE_API_KEY:}
        model: qwen3-tts-flash-realtime
        voice: Cherry
        response-format: pcm
    realtime:
      enabled: true
      api-key: local-dev-secret
```

`examples` 演示 Runner 也支持直接引用注册名（如 `--tela.fati.demo.llm.provider=ds`、`--tela.fati.demo.tts.provider=qwen-ws-tts`、`--tela.fati.demo.voice.asr=qwen-ws-asr`、`--tela.fati.demo.vad-asr.asr=qwen-ws-asr`）。松散 Map 键名做了 `base-url`/`baseUrl`/`base_url` 等价归一化与启动期必填参数校验，可用 `strict-keys: true` 让拼错的键名直接报错拒绝启动（异常和日志绝不打印 API Key）。

---

## OpenAI Realtime 服务端

连接地址：`ws://<host>:8080/v1/realtime`（启用 `tela.fati.realtime.enabled=true` + Web 环境 + 四引擎 Bean）。

- **上行**：JSON 文本帧 `input_audio_buffer.append`（Base64 24kHz mono PCM16，重采样到 16k 送 VAD/ASR）。除 `session.update` 外，还支持 `input_audio_buffer.commit`（手动提交识别）、`input_audio_buffer.clear`、`response.create`（主动触发回复，可单次覆盖 `instructions`/`tools`/`tool_choice`）、`conversation.item.create`（文本消息与 `function_call_output`）与 `response.cancel`（真取消 LLM/TTS 并严格只发一次 `cancelled`）。
- **turn_detection 双模式**：默认（不传 `turn_detection`）保持 `server_vad` 自动 VAD 切句回答与 barge-in；传 `session.audio.input.turn_detection: null`（GA）或 `session.turn_detection: null`（beta）切到按键说话手动模式（append 攒缓冲 -> commit 识别 -> response.create 回复），随时可改回 `{type:"server_vad"}`。
- **下行**：`session.created` → `input_audio_buffer.speech_started`/`speech_stopped`（手动模式无此自动事件）→ `input_audio_buffer.committed`/`conversation.item.input_audio_transcription.completed` → `response.created` → 多个 `response.output_audio.delta`（24kHz mono PCM16 base64）→ `response.done`（`status` 为 `completed`/`cancelled`/`failed`）。配置 `session.tools`（Realtime 扁平工具定义自动转嵌套）后，模型调用工具时下发官方 `response.function_call_arguments.delta`/`.done` 与 `response.output_item.added`/`.done` 事件并在 `response.done.response.output` 携带 `function_call` 项（工具闭环依赖底层 LLM 发出 `ToolCallEvent`，当前 `OpenAiLlmEngine` 支持）。
- **鉴权**：设置 `tela.fati.realtime.api-key` 后，客户端握手需带 `Authorization: Bearer <api-key>`。
- **TTS 兼容**：即使 `tts.provider=edge`（输出 MP3），服务端也会自动经 `PcmTtsEngine` 转成 24kHz PCM16 发送。

快速启动示例（在仓库根目录，已执行过 `build-native` 和 `install-sherpa-onnx`）：

```bash
# Git Bash / Linux / macOS：需要本机可访问的 ASR 模型目录与 Ollama 服务（也可自定义 ASR Bean）
java --enable-native-access=ALL-UNNAMED \
  -jar tela-fati-examples/target/tela-fati-examples-1.0.0-rc1.jar \
  --spring.main.web-application-type=servlet \
  --tela.fati.realtime.enabled=true \
  --tela.fati.realtime.api-key=secret123 \
  --tela.fati.tts.provider=edge \
  --tela.fati.asr.model-dir=/path/to/sense-voice \
  --tela.fati.asr.provider=offline \
  --tela.fati.ollama.base-url=http://localhost:11434 \
  --tela.fati.ollama.model=qwen2.5:7b
```

协议字段级映射与未支持事件的宽容处理策略见 [docs/voice-pipeline-and-protocols.md](docs/voice-pipeline-and-protocols.md#openai-realtime-兼容服务端)。

---

## xiaozhi-esp32 服务端

连接地址：`ws://<host>:8080/xiaozhi/v1/`（**注意末尾斜杠 `/`**）。支持协议版本 **v1 / v2 / v3**：文本帧为 JSON，二进制帧按版本分别为 **v1 裸 Opus**、**v2 16 字节大端头（含 timestamp）**、**v3 4 字节头**。此外可开启独立的 **MQTT + UDP** 传输桥。

- **设备端配置**：OTA / 后台把 WebSocket 服务器地址设为 `ws://<你的IP>:8080/xiaozhi/v1/`。协议版本协商：显式 `hello.version`（1/2/3）优先，否则看握手头 `Protocol-Version`，默认 1；服务端 `hello` 固定回 `transport: "websocket"`（v2/v3 附带 `version`）。若配置了 `tela.fati.xiaozhi.api-key`，固件请求头填 `Authorization: Bearer <相同值>`。
- **二进制帧容错**：v2/v3 帧长过短、长度字段越界或未知 type 宽容忽略不断连；`type=1`（JSON）二进制负载按文本 JSON 同样处理；支持设备发 `goodbye` 关闭会话。
- **MQTT + UDP 传输桥（可选）**：设 `tela.fati.xiaozhi.mqtt.enabled=true`（需依赖 `tela-fati-mqtt`）即在本机内嵌 MQTT 3.1.1 Broker（默认 1883）与 UDP 音频端口（默认 8884）上提供官方固件 `transport:"udp"` 模式的 AES-128-CTR 加密 UDP 音频 + MQTT 控制通道，与 WebSocket 端点独立可同开、共享引擎与会话并发上限。详细配置与 ESP32 NVS/外部 OTA 参数见 [mqtt-and-xiaozhi-transports.md](docs/mqtt-and-xiaozhi-transports.md)。
- **三种 `listen` 模式**：
  - `manual`：按键/手动模式，`listen start` 到 `listen stop` 之间缓存语音，停止后一次 ASR → LLM → TTS；
  - `auto`：服务端 VAD 自动切句模式，VAD 判定说完一句即触发一轮回复；
  - `realtime`：唤醒词门控 + 全双工打断模式（唤醒未命中时拦截音频，命中后进入对话并支持插话打断）。
- **编解码全自研**：上行用 `OpusDecoder`（默认 16k 单声道，可根据设备 `hello` 采样率自适应），下行用 `OpusEncoder`（默认 24kHz / 60ms 帧 / 24kbps）由专用守护线程按 `pacing-ms`（默认 55ms）节奏发包，Edge TTS 的 MP3 自动经自研解码 + libsoxr 重采样转成下行采样率 PCM 再编码。

协议 JSON 字段与消息时序详见 [docs/voice-pipeline-and-protocols.md](docs/voice-pipeline-and-protocols.md#xiaozhi-esp32-服务端)。

---

## 本地模型目录

只有使用 sherpa-onnx 本地引擎（或演示默认 `auto` 模式自动探测本地模型）时才需要模型文件。模型全部来自 **sherpa-onnx 官方发布的预训练 ONNX 模型**（Kaldi-fbank / SenseVoice / Zipformer / VITS / Silero VAD / KWS），从官方 Release 或 Hugging Face 的 `k2-fsa` 组织下载：

- 官方 Release 页面（含模型压缩包链接说明）：`https://github.com/k2-fsa/sherpa-onnx/releases` 与 sherpa-onnx 文档的预训练模型页。
- 提示：从 Hugging Face 直接下载时**务必下载真实 `.onnx` 文件**（单文件通常几 MB 到几百 MB），不要下载只有约 130 字节的 Git LFS pointer 文本文件。`ModelFiles.requireModel` 会跳过 `<=1024` 字节的伪模型，但如果目录里只有 LFS 指针文件仍会报找不到模型。

演示代码约定的目录布局（传给 `--tela.fati.demo.models=<根目录>`）：

```text
<models 根目录>/
├── silero_vad.onnx                         # 可选：存在且 vad.provider 非 adaptive 时用 Silero，否则自动回退 AdaptiveVadEngine
├── sense-voice/                            # 离线 ASR（SenseVoice）
│   ├── model.int8.onnx                     # 或任意 model*.onnx（优先选非 LFS 指针的 int8）
│   └── tokens.txt
├── streaming-zipformer-zh-14M/             # 流式 ASR（Zipformer 中文小模型或任意兼容流式目录）
│   ├── encoder.int8.onnx                   # 或 encoder-*.onnx（ModelFiles 以 "encoder" 前缀查找 >1KB 的 .onnx）
│   ├── decoder.int8.onnx                   # 以 "decoder" 前缀查找
│   └── tokens.txt
└── vits-melo-tts-zh_en/                    # 本地 TTS（VITS）
    ├── model.onnx                          # 以 "model" 前缀查找真实 .onnx
    ├── tokens.txt
    └── lexicon.txt                         # 可选：存在则传给 SherpaTtsEngine，不存在传 ""
```

> `vits-melo-tts-zh_en`、`sense-voice`、`streaming-zipformer-zh-14M` 这几个子目录名是 **Demo 程序为了零配置自动寻找模型而约定好的目录名**。在你自己的应用里：
> - 使用 starter 自动装配时，路径由你的配置项（`tela.fati.tts.model-path` / `tokens-path` / `lexicon-path`、`tela.fati.asr.model-dir` 等）决定，不受上述目录名限制。
> - 手动编程构造且目录内已按 `model*.onnx` / `tokens.txt`（VITS 可带 `lexicon.txt`）放置模型时，可直接用静态目录工厂 `SherpaAsrEngine.fromDir(Path.of(dir), 16000)` 和 `SherpaTtsEngine.fromDir(Path.of(ttsDir))`，它们内部通过 `ModelFiles` 自动跳过 Git LFS 指针文件并优先选 `int8` 模型；流式 ASR 与 KWS 直接传目录给 `new SherpaStreamingAsrEngine(dir, sr)` / `new SherpaKeywordSpotter(dir, keywordsFile, sr)` 即可。

---

## 示例程序一览

所有演示都由 `tela-fati-examples` fat jar 中的 `CommandLineRunner` 承载，通过 `--tela.fati.demo.<名字>=true` 开启，进程执行完演示后退出（非 Web 模式）：

| 演示参数 | 作用 | 需要的模型 / 网络 | 相关可调参数（括号内为默认值） |
| --- | --- | --- | --- |
| `--tela.fati.demo.codec=true` | 6 组编解码与信号处理全链路演示（WAV、Opus+Ogg 回路、MP3 编码+分片解码、Speex WB、重采样、降噪） | **零模型、零网络**（仅需 `tela_audio`） | `--tela.fati.demo.codec.output-dir=codec-demo-output` |
| `--tela.fati.demo.edge-tts=true` | 调 Edge TTS 合成文本，按输出扩展名直接写 `.mp3`、解码写 `.wav` 或重采样+Opus 编码+Ogg 写 `.opus` | 需要外网访问 Edge TTS | `--tela.fati.demo.edge.text=...`、`.voice=zh-CN-XiaoxiaoNeural`、`.output=edge-output.mp3`（后缀决定 `.wav` / `.opus` / `.mp3`） |
| `--tela.fati.demo.llm=true` | 控制台流式逐字打印 LLM 回复 | Ollama 本地服务或 OpenAI 兼容接口 | `--tela.fati.demo.llm.provider=ollama`（或 `openai`）、`.ollama.base-url=http://localhost:11434`、`.ollama.model=qwen2.5:7b`、`--tela.fati.llm` 对应的演示覆盖参数 `--tela.fati.demo.llm.base-url`、`.api-key`、`.model`、`--tela.fati.demo.prompt=...` |
| `--tela.fati.demo.pipeline=true` | LLM 流式分句 → TTS（`PcmTtsEngine` 归一化为 PCM）→ 输出 WAV / MP3 / Ogg Opus（按文件后缀选择） | Ollama（或 OpenAI）+ 本地 TTS 目录或 Edge 网络 | `--tela.fati.demo.models=<models根>`、`--tela.fati.demo.tts.provider=auto`（`auto` 找到 `<models>/vits-melo-tts-zh_en` 用本地，否则 Edge；可强制 `edge`/`local`）、`--tela.fati.demo.output=pipeline-output.wav`（支持 `.wav`/`.mp3`/`.opus`）、`--tela.fati.demo.prompt=...` |
| `--tela.fati.demo.vad-asr=true` | 读取任意采样率 WAV（自动混单声道并重采样到 16k）→ VAD 切句 → ASR 打印每段文本 | **需指定测试 WAV 路径**；ASR 需本地模型目录 | `--tela.fati.demo.wav=<文件.wav>`、`--tela.fati.demo.models=<models根>`、`--tela.fati.demo.vad.provider=auto`（存在 `silero_vad.onnx` 用 silero，否则自适应 VAD）、`--tela.fati.demo.vad-asr.asr=auto`（优先找 `sense-voice` 离线 ASR，其次 `streaming-zipformer-zh-14M`） |
| `--tela.fati.demo.voice-chat=true` | 完整 VAD → ASR → LLM → TTS 对话闭环（支持文件模拟麦克风或真实麦克风输入、扬声器播放） | 本地 ASR 模型 + Ollama/OpenAI + 本地 TTS 或 Edge；`mic` 模式需声卡 | `--tela.fati.demo.voice.input=wav`（或 `mic`）、`.voice.wav=<路径>`、`.voice.play=true`、`.voice.output=voice-output.wav`、`.voice.playback-rate=24000`、`.voice.vad=auto`、`.voice.asr=auto`、`.voice.tts=auto`、`--tela.fati.demo.models=<models根>` |

示例：

```bash
# 1) Edge TTS 直接产出 .opus 文件（内部自动 MP3 解码 + 重采样 + Opus 编码 + Ogg 封装）
java --enable-native-access=ALL-UNNAMED \
  -jar tela-fati-examples/target/tela-fati-examples-1.0.0-rc1.jar \
  --tela.fati.demo.edge-tts=true \
  --tela.fati.demo.edge.output=edge-output.opus \
  --tela.fati.demo.edge.text="你好，这是完全自研编解码链路输出的 Opus 文件。"

# 2) LLM + TTS 分句合成并输出 Opus（本地 Ollama，TTS 自动选择）
java --enable-native-access=ALL-UNNAMED \
  -jar tela-fati-examples/target/tela-fati-examples-1.0.0-rc1.jar \
  --tela.fati.demo.pipeline=true \
  --tela.fati.demo.tts.provider=edge \
  --tela.fati.demo.output=pipeline-output.opus \
  --tela.fati.demo.prompt="介绍一下你们项目的三个特点。"

# 3) 离线 VAD + ASR 切句识别一个 44.1kHz 立体声录音文件
java --enable-native-access=ALL-UNNAMED \
  -jar tela-fati-examples/target/tela-fati-examples-1.0.0-rc1.jar \
  --tela.fati.demo.vad-asr=true \
  --tela.fati.demo.wav=/path/to/test.wav \
  --tela.fati.demo.models=/path/to/models \
  --tela.fati.demo.vad.provider=adaptive
```

---

## 目录结构

```text
TelaFati/
├── .editorconfig                  # 编辑器缩进/换行/编码约定
├── .gitattributes / .gitignore     # Git 换行归一化（脚本 LF、ps1/cmd CRLF）与精确忽略规则
├── .mvn/
│   ├── jvm.config                 # Maven 自身 JVM 的 compiler 模块开放与 native-access 参数
│   └── wrapper/                   # Maven 3.9.16 only-script wrapper 配置
├── .github/
│   ├── workflows/                 # build.yml（三平台门禁）与 release.yml（v* tag 在 6 个原生 runner 构建全平台产物并发布 GitHub Release）
│   ├── ISSUE_TEMPLATE/            # bug_report.yml / feature_request.yml / config.yml
│   └── pull_request_template.md
├── config/checkstyle/             # Checkstyle 规则集与精确豁免配置
├── docs/                          # 项目文档中心（含文档编写规范与同步矩阵）
├── native/                        # 自研 C wrapper 全部源码、CMake、deps.sha256 与原生测试
│   ├── include/tela_audio.h
│   ├── src/                       # ta_api / ta_util / codecs / dsp / resample
│   ├── third_party/minimp3.h      # CC0 MP3 解码单头库
│   ├── cmake/ThirdParty.cmake     # 第三方静态库下载、SHA256 校验与 CMake 原生构建
│   └── tests/test_ta.c
├── scripts/
│   ├── build-native.sh / .ps1     # 编译 tela_audio 并运行 test_ta（自动探测 w64devkit）
│   ├── install-sherpa-onnx.sh / .ps1 # 安装官方 sherpa-onnx 2.0.3 jar 到本地 Maven 仓库
│   ├── check-docs.sh              # 文档链接、H1、换行、命名规范自检（CI 门禁）
│   └── package-native-classifiers.sh # 由 6 平台原生库目录打包并自检 6 个 classifier jar 与 all jar
├── tela-fati-bom/                 # Maven BOM
├── tela-fati-core/                # 基础模型、事件（含 ToolCallEvent）、PCM/WAV、Flow、分句器、自研 Json
├── tela-fati-mqtt/                # 纯 JDK MQTT 3.1.1 编解码、内嵌 Broker 与客户端（零第三方依赖）
├── tela-fati-vad/                 # VAD SPI + AdaptiveVadEngine
├── tela-fati-asr/ / tela-fati-llm/ / tela-fati-tts/  # 纯 SPI 接口模块
├── tela-fati-codec/               # JNA Direct Mapping、编解码/重采样/预处理/Ogg 封装
├── tela-fati-local/               # sherpa / Ollama / OpenAI / Edge TTS / PcmTtsEngine
├── tela-fati-spring-boot-starter/ # 自动装配、Pipeline、Realtime 与 Xiaozhi 服务端
├── tela-fati-examples/            # 演示 Runner 与 fat jar
├── deps.env                       # 第三方 C 依赖版本与 URL 唯一数据源
├── pom.xml                        # Java 21 release、插件锁定与 Spotless/Checkstyle verify 门禁
├── Makefile                       # Git Bash / Linux / macOS 便捷目标（make help）
├── README.md / CHANGELOG.md / CONTRIBUTING.md / CLAUDE.md
└── NOTICE / THIRD_PARTY_NOTICES.md
```

---

## 质量门禁与工程规范

本项目把代码风格、静态卫生和文档链接检查都固化为可重复执行的命令，本地与 CI 完全同口径：

```bash
# 1. 自动格式化（google-java-format AOSP 4 空格 + import 清理排序 + 空白清理）
./mvnw -B -ntp spotless:apply

# 2. 完整验证：Java 21 release 编译 + 全部 JUnit 测试 + Spotless check + Checkstyle check
./mvnw -B clean verify

# 3. 文档自检（docs 文件名小写 kebab-case、单 H1、无死链、LF 且末尾换行）
bash scripts/check-docs.sh

# 4. 原生 C 层测试（严格告警 -Wall -Wextra -Werror / MSVC /W4 /WX 下零告警编译）
bash scripts/build-native.sh
```

门禁职责分离原则（避免工具互相打架）：
- **Spotless 管排版**（缩进、换行、import 顺序与未用 import、行尾空白、EOF 换行、`pom.xml` 空白与换行）；
- **Checkstyle 管语义卫生与命名**（禁 Tab、禁 `import x.*`、命名驼峰、空块必须注释、`UnusedImports`、禁 `printStackTrace()`、禁库代码 `System.out`——只有 `LlmDemoRunner` 逐字打印控制台回复在 `suppressions.xml` 精确豁免；JNA 绑定类 `TelaAudioLibrary` 因方法名必须与 C 符号一致而精确豁免 `MethodName`/`ParameterName`）。不在 Checkstyle 中开启与格式化器重叠的缩进/行宽规则。
- **文档规范**：详见 [docs/README.md](docs/README.md#文档编写规范)（含文件名规则、代码—文档同步矩阵、提交前检查要求）。贡献流程与 Conventional Commits（`type(scope): 中文描述`）规范见 [CONTRIBUTING.md](CONTRIBUTING.md)，AI 协作手册与底层铁律见 [CLAUDE.md](CLAUDE.md)。

Makefile 快捷入口（Git Bash / Linux / macOS）：`make help`、`make native`、`make sherpa`、`make format`、`make verify`、`make docs-check`、`make bootstrap`。

---

## 文档导航

GitHub 打开 [`docs/`](docs/README.md) 目录会自动渲染索引页。

| 入口 / 专题 | 内容 |
| --- | --- |
| **[docs/README.md](docs/README.md)** | **文档中心索引 + 文档编写规范 + 代码—文档同步矩阵 + 自动门禁说明** |
| [docs/architecture.md](docs/architecture.md) | 总体架构 Mermaid 图、12 模块职责与依赖边界、C wrapper 目录与符号隐藏、事件模型、全双工打断状态机、自动装配矩阵 |
| [docs/native-codec-api.md](docs/native-codec-api.md) | C ABI 全参考：31 个 `ta_*` 函数、全部 `TA_PARAM_*` ID 与默认值/动态可调性、错误码、句柄状态机、PLC/FEC/MP3 FIFO 行为、ABI 版本规则与新增 codec 指南 |
| [docs/codec-and-audio.md](docs/codec-and-audio.md) | Java `codec` 包逐个类的使用指南：Opus/MP3/Speex/重采样/预处理/Ogg/WAV 的代码示例、参数语义、线程安全与常见坑 |
| [docs/voice-pipeline-and-protocols.md](docs/voice-pipeline-and-protocols.md) | SPI 契约、本地/云端引擎实现对照、`SentenceSplitter` 规则、`VoicePipeline` 打断保证、`WakeWordGate`、Realtime 与 Xiaozhi 协议字段/事件完整映射 |
| [docs/mqtt-and-xiaozhi-transports.md](docs/mqtt-and-xiaozhi-transports.md) | `tela-fati-mqtt` 纯 JDK MQTT 3.1.1 Broker/Client 用法、xiaozhi MQTT+UDP（AES-128-CTR）桥配置与帧格式、ESP32 NVS 与外部 OTA 参数对接 |
| [docs/providers-and-models.md](docs/providers-and-models.md) | 多供应商与模型全指南：LLM/ASR/TTS/Embedding `type` 与预设总表、OpenAI `options` 工具与多模态透传、Qwen/CosyVoice/Paraformer WebSocket 协议、阿里/火山 HTTP SSE、Claude 原生、Map 注册表防错、标点恢复与完整 YAML 模板 |
| [docs/rag-and-embeddings.md](docs/rag-and-embeddings.md) | RAG 检索底座：`tela-fati-rag` 的 Embedding/VectorStore/Reranker/KnowledgeBase SPI、`TextChunker`/`KeywordIndex`/`InMemoryVectorStore`/`HybridKnowledgeBase`/`WeightedReranker`、Embedding 供应商与 `ProviderEngineFactory.createEmbedding` 预设、外部向量库与厂商知识库接入 |
| [docs/build-and-packaging.md](docs/build-and-packaging.md) | 工具链准备、`deps.env` + `deps.sha256` 供应链升级流程、CMake 选项、JAR native 打包 profile、`NativeAudio` 五步加载流程图、多平台分发与构建排障表 |
| [CONTRIBUTING.md](CONTRIBUTING.md) | 贡献流程、分支与 Conventional Commits 规范、Spotless/Checkstyle 工作流、C ABI 检查清单、PR 自检项 |
| [CLAUDE.md](CLAUDE.md) | 面向 AI 助手（Claude Code 等）与深度贡献者的仓库手册：模块依赖铁律、C ABI 铁律、历史踩坑防回退清单、测试铁律、禁止事项 |
| [CHANGELOG.md](CHANGELOG.md) | 版本更新记录（首个自研里程碑功能清单） |
| [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) | 第三方组件版本、许可证与 LGPL 动态库边界及零 LGPL 构建说明 |

---

## 常见问题与排障

<details>
<summary><strong>Q1：运行时报错 <code>无法加载自研音频 native 库 tela_audio</code> 或 <code>UnsatisfiedLinkError</code>？</strong></summary>

按以下顺序排查：
1. 是否先执行过 `bash scripts/build-native.sh`（或 `.ps1`）？确认 `native/build/` 下确实存在 `tela_audio.dll`（或 `.so` / `.dylib`）。
2. 如果是在仓库目录里开发运行，`NativeAudio` 会自动从当前工作目录向上找最多 5 层 `native/build`；如果你把 fat jar 拷到别的目录运行，确认 jar 内确实包含当前平台的 native：
   ```bash
   jar tf tela-fati-examples/target/tela-fati-examples-1.0.0-rc1.jar | grep native
   ```
   若没有 `native/windows-x86_64/tela_audio.dll` 之类条目，说明打包前没编 native（资源插件配了 `failOnError=false` 不会报错），请先编 native 再 `./mvnw clean package`。
3. 任何情况下都可以显式指定动态库文件或所在目录强制加载：
   ```bash
   java -Dtela.audio.native.path=/abs/path/to/native/build \
        --enable-native-access=ALL-UNNAMED -jar your-app.jar
   ```
4. 查看详细加载失败原因：`NativeAudio.lastFailure()` 保留了首次失败堆栈。

</details>

<details>
<summary><strong>Q2：提示 <code>tela_audio ABI 不匹配: native=0x10000, java=0x...</code>？</strong></summary>

说明你改了 C ABI 或更新了 Java 代码，但运行时加载到了旧的 DLL/SO：
- 重新执行 `scripts/build-native` 并重跑 `./mvnw -B clean install`。
- 如果你曾在旧版本下运行过 fat jar，检查 JVM 是否传了 `-Dtela.audio.native.path` 指向旧目录；也可以清理临时解压缓存目录 `${java.io.tmpdir}/tela-audio-native/` 再启动。

</details>

<details>
<summary><strong>Q3：Maven 报 <code>Could not find artifact com.k2fsa.sherpa.onnx:sherpa-onnx-jvm:2.0.3</code>？</strong></summary>

sherpa-onnx 官方没有把这个 Java artifact 发到 Maven Central，必须通过官方脚本放进本地仓库：
```bash
bash scripts/install-sherpa-onnx.sh auto    # Git Bash / Linux / macOS
# 或者 PowerShell：.\scripts\install-sherpa-onnx.ps1
```
如果 Maven 使用了自定义本地仓库路径（如 `settings.xml` 的 `<localRepository>` 或 `-Dmaven.repo.local=...`），请设置环境变量 `MAVEN_REPO_LOCAL` 指向同一个仓库路径后再运行安装脚本。检查实际生效仓库路径：
`./mvnw help:evaluate -Dexpression=settings.localRepository -q -DforceStdout`。

</details>

<details>
<summary><strong>Q4：启动 Realtime 或 Xiaozhi 后连接 404 / 立即被拒绝，或者服务端根本没监听端口？</strong></summary>

- **端口没监听**：示例 `application.yml` 默认 `spring.main.web-application-type: none`。启动服务端必须加 `--spring.main.web-application-type=servlet`（或在 `application.yml` 改为 `servlet`），并确保 classpath 有 Web 容器（`spring-boot-starter-websocket` 已传递 `webmvc`/Tomcat，需显式引入）。
- **连接 404**：
  - Realtime 路径是 `/v1/realtime`（无尾斜杠），需要 `tela.fati.realtime.enabled=true`；
  - Xiaozhi 路径是 `/xiaozhi/v1/`（**有尾斜杠**），需要 `tela.fati.xiaozhi.enabled=true`；
  - 两个端点都要求容器中同时有 `StreamingVadEngine`、`AsrEngine`、`StreamingLlmEngine`、`StreamingTtsEngine` 四个 Bean（默认 TTS 需要 `tts.provider=edge` 或 `tts.model-path` 或 `tts.provider` 命中 `providers` 注册表；默认 ASR 需要 `asr.model-dir` 或 `asr.provider` 命中 `providers` 注册表；自己 `@Bean` 提供 ASR/TTS 也可以）。
- **立即收到 `invalid_api_key` 关闭**：握手 `Authorization` 头格式必须是精确的 `Bearer <key>`（`Bearer` 后一个英文空格），不是裸 key。

</details>

<details>
<summary><strong>Q5：为什么配置了 <code>tts.provider=local</code> 默认，启动后却没有自动创建本地 TTS Bean？</strong></summary>

`TelaFatiAutoConfiguration` 的 TTS Bean 使用自定义条件 `ProviderBeanConditions.TtsCondition`（底层用 Spring `Binder` 判断）：只有 `tts.provider` 命中 `tela.fati.providers` 注册表、等于 `edge`、或配置了非空 `tela.fati.tts.model-path` 时才创建 Bean。只写 `provider: local` 而不给模型路径不会创建 TTS Bean（此时如果你需要 TTS，请配置模型路径，或改 `tts.provider: edge` / 配置注册表云端 TTS，或自行声明 `StreamingTtsEngine` Bean）。

</details>

<details>
<summary><strong>Q6：Qwen 实时 TTS 报 <code>current user api does not support http call</code>，或者想用千问 WebSocket 的 ASR/TTS？</strong></summary>

`qwen3-tts-flash-realtime` 等带 `-realtime` 后缀的千问实时模型**只开放 WebSocket 协议**，不能走 HTTP `/audio/speech` 或 HTTP SSE 接口。本项目已经内置了两类阿里 WebSocket 客户端（均基于 JDK 自带 `HttpClient.newWebSocketBuilder()` 自研，零第三方 SDK）：

- **千问 WebSocket 实时 ASR**（`qwen3-asr-flash-realtime`）：`type: dashscope-realtime-asr`（端点 `/api-ws/v1/realtime?model=...`）；
- **千问 WebSocket 实时 TTS**（`qwen3-tts-flash-realtime`）：`type: dashscope-realtime-tts`；
- **CosyVoice 双工 WebSocket TTS**：`type: dashscope-ws-tts`（`/api-ws/v1/inference`，二进制帧下发）；
- **Paraformer 双工 WebSocket ASR**：`type: dashscope-ws-asr`（`/api-ws/v1/inference`，二进制帧上行）。

配置示例见上文「多供应商与模型接入」与 [docs/providers-and-models.md](docs/providers-and-models.md)。注意百炼北京地域与新加坡地域的 API Key 和域名不通用，千问 WS 调用失败先核对 Key 地域是否匹配 `base-url`。

</details>

<details>
<summary><strong>Q7：CMake 下载依赖或安装 sherpa 时网络超时 / GitHub 连接被重置？</strong></summary>

- CMake 构建的 `ta_fetch_archive` 内置多个官方源（`downloads.xiph.org`、`downloads.sourceforge.net`、`codeload.github.com` 及 SourceForge 镜像），按顺序自动重试，并强制 SHA256 校验与 `TLS_VERIFY ON`。第一次成功下载后缓存于 `~/.cache/tela-audio-deps/`，后续离线可构建。
- `scripts/install-sherpa-onnx.sh` 先直连 GitHub，失败后自动使用 GitHub 官方 IP + `curl --resolve` 直连（保持 TLS 证书验证，不使用不安全的 `-k`），并检查下载文件 `PK` 头防止把 HTML 错误页当 jar。
- 完全离线环境：可在有网机器提前下载好 5 个 C 源码压缩包放入 `~/.cache/tela-audio-deps/`，以及 sherpa jar 放入 `~/.cache/tela-audio-deps/sherpa/` 后再运行脚本（脚本命中合法缓存会直接复用）。

</details>

<details>
<summary><strong>Q8：本地模型加载报错或模型文件大小只有 100 多字节？</strong></summary>

这是 **Git LFS 指针文件**（文件内容是 `version https://git-lfs.github.com/spec/v1 ...`），不是真正的 `.onnx`！解决：
- 如果通过 `git clone` 下载的模型仓库：在模型仓库目录执行 `git lfs install && git lfs pull`；
- 或者直接去 Hugging Face / sherpa-onnx Release 页面下载打包好的模型 `.tar.bz2` / `.zip` 压缩包解压（压缩包内是真实权重文件）。
`ModelFiles.requireModel` 会自动跳过 `<=1024` 字节的小文件并优先挑选 `int8` 真实模型，但也请确保解压后的模型文件名前缀匹配（如流式 ASR 目录下需有 `encoder*.onnx` 和 `decoder*.onnx`）。

</details>

<details>
<summary><strong>Q9：Edge TTS 合成失败或连接超时？</strong></summary>

Edge TTS 是微软在线 WebSocket 服务，需要能访问微软外网端点（公司网络代理或防火墙可能拦截）。测试内网隔离环境请使用本地 `SherpaTtsEngine`（VITS）或自定义 TTS Bean。Edge TTS 输出的 MP3 在本项目内已经自动走自研解码器重采样为 PCM，不需要任何第三方解码器，若报错请先确认网络连通性。

</details>

更多底层原因与排障命令见 [docs/build-and-packaging.md](docs/build-and-packaging.md#构建常见问题排查)。

---

## 路线图

以下是尚未完成或计划后续迭代的增强项（不代表当前版本已具备）：

- [ ] **原生层扩展封装**：WebRTC AEC 回声消除（或 SpeexDSP AEC 调优封装）与更丰富的噪声抑制参数；FLAC 无损编解码 C wrapper 评估；`OggOpusWriter` 支持 RTP/Opus 带内冗余打包封装辅助。
- [x] **Native 全平台分发产物**（已完成）：Maven 平台分类器（classifier）完整 codec 包（`windows-x86_64` 等 6 个平台）与全平台合一 `tela-fati-codec` `classifier=all` uber-native jar，一键打包自检脚本 `scripts/package-native-classifiers.sh`，以及 CI 在 6 个原生架构 runner（含 ARM64 runner 与 Windows MSVC ARM64）原生编译运行 `test_ta` 并自动产出 Releases 附件与隔离加载冒烟自检。
- [x] **协议增强与 MQTT 模块**（已完成）：xiaozhi-esp32 WS v2/v3 带协议头二进制帧与 `Protocol-Version`/`hello.version` 协商；MQTT 重写到独立纯 JDK 模块 `tela-fati-mqtt`（3.1.1 编解码 + Broker + Client）并提供 xiaozhi MQTT + UDP（AES-128-CTR）传输桥；OpenAI Realtime 支持 `input_audio_buffer.commit`/`clear` 手动提交、`response.create` 主动触发回复、`turn_detection` 手动/VAD 切换与 function calling 事件闭环；LLM `options` 增加工具定义与多模态图片透传及 `ToolCallEvent`。
- [ ] **本地模型族与高级 WS/UDP 协议扩展**：本地 Ten-VAD、本地 Paraformer/Whisper 多模型族与本地 Kokoro/Matcha TTS 适配（sherpa jar 已内置配置类）；火山豆包私有二进制 WS（双向流式 TTS/ASR）与讯飞 HMAC WS；阿里云 Paraformer 异步 OSS 文件转写（需文件 URL 与任务轮询）；MQTT `udp_probe` HMAC 探活与 OTA HTTP 服务端点；`AnthropicLlmEngine`/`OllamaLlmEngine` 原生 `ToolCallEvent` 桥接。
- [x] **云端引擎生态与 Map 注册表**（已完成）：`tela.fati.providers` Map 动态注册表、`ProviderSpec` 键名归一化与 `strict-keys` 校验；OpenAI 兼容 LLM 多厂商预设与 `extraBody`、Claude 原生 `/v1/messages`；OpenAI 兼容 `/audio/transcriptions` ASR、百炼 `qwen3-asr-flash`、千问/Paraformer WebSocket ASR；OpenAI 兼容 `/audio/speech`、百炼 HTTP SSE 与千问/CosyVoice WebSocket TTS、火山豆包 V3 HTTP SSE TTS；CT-Transformer 标点恢复后处理。
- [ ] **发布到 Maven Central**：通过 Sonatype Central Portal 发布正式 `1.0.0` 版本（含 GPG 签名、Javadoc jar、Sources jar 与规范的 SCM/License 元数据），让使用者免本地构建直接 Maven 拉取。

---

## 许可证

- 本仓库自研代码以 **[Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0)** 授权（见 [NOTICE](NOTICE)）。
- `tela_audio` 内嵌了 **libsoxr（LGPL-2.1-or-later）** 与 **libmp3lame（LGPL-2.1-or-later）** 静态库，以独立动态库形式经 JNA 动态加载；其余内嵌组件 libopus、Speex/SpeexDSP 为 BSD-3-Clause，minimp3 为 CC0。完整的许可证义务、边界说明与**零 LGPL 组件的 CMake 关闭选项**（`-DTA_WITH_LAME=OFF -DTA_WITH_SOXR=OFF`）请阅读 **[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)**。
- Java 依赖：JNA（Apache-2.0 OR LGPL-2.1，本项目按 Apache-2.0 使用）、Spring Boot（Apache-2.0）、sherpa-onnx（Apache-2.0，需运行安装脚本从官方 Release 获取）。使用 Edge TTS 在线服务时请自行遵守微软服务条款。

**致谢与参考**：
- Tela Fati 早期版本的语音引擎分层理念与项目积累（当前版本在其基础上完全自研重写并替代原实现）；
- `audio-codec-api` 音频接口组织思路参考；
- [libopus](https://www.opus-codec.org/)、[libsoxr](https://sourceforge.net/projects/soxr/)、[Speex](https://www.speex.org/)、[LAME](https://lame.sourceforge.io/)、[minimp3](https://github.com/lieff/minimp3)、[JNA](https://github.com/java-native-access/jna)、[sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) 以及开源社区 [edge-tts](https://github.com/rany2/edge-tts) 与 [xiaozhi-esp32](https://github.com/78/xiaozhi-esp32) 协议文档。
