<div align="center">

# Tela Fati

**可组合的 VAD / ASR / LLM / TTS 工具集（Java）**

provider 无关 · 二次开发友好 · OpenAI Realtime 协议兼容

[![build](https://github.com/lincanyitse/Tela-Fati/actions/workflows/build.yml/badge.svg)](https://github.com/lincanyitse/Tela-Fati/actions/workflows/build.yml)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
[![Java](https://img.shields.io/badge/Java-17%2B-orange.svg)](https://openjdk.org/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.1.3-6DB33F.svg)](https://spring.io/projects/spring-boot)

</div>

## 特性

- **双接口 SPI**：每个能力都有非流式（`XxxEngine`）与流式（`StreamingXxxEngine`）接口，流式以 default 方法桥接非流式调用——离线引擎（如 SenseVoice）无需伪造流式，流式引擎自动获得阻塞调用
- **零侵入编排**：`TelaFatiPipeline` 把 LLM 流式输出实时分句、逐句送 TTS 合成（边想边说），句级串行天然形成反压
- **语音助手级体验**：`VoicePipeline` 全双工对话——用户开口即打断播报（barge-in）、`ChatSession` 多轮记忆
- **OpenAI Realtime 兼容服务端**：`/v1/realtime` WebSocket 端点，协议兼容 OpenAI，实现全本地、可自托管
- **provider 无关**：本地（sherpa-onnx / Ollama）与云端（Edge TTS / OpenAI 兼容 LLM）可自由组合
- **全平台**：win / linux / macOS × x64 / arm64 native 自动选择，CI 三平台矩阵守护
- **零额外 HTTP 依赖**：Ollama / OpenAI（SSE）与 Edge TTS（WebSocket）均基于 JDK 11+ `HttpClient` 实现

## 目录

- [引擎矩阵](#引擎矩阵)
- [项目结构](#项目结构)
- [技术栈](#技术栈)
- [快速开始](#快速开始)
- [在你的项目中使用](#在你的项目中使用)
- [二次开发](#二次开发)
- [路线图](#路线图)
- [许可证](#许可证)

## 引擎矩阵

| 能力 | 接口 | 实现 | 说明 |
| --- | --- | --- | --- |
| VAD | `StreamingVadEngine` | `SherpaVadEngine`（local） | silero，流式切分语音段 |
| ASR | `AsrEngine` / `StreamingAsrEngine` | `SherpaStreamingAsrEngine`（local）/ `SherpaAsrEngine`（local） | 流式 zipformer（段内 partial 渐进）/ SenseVoice 离线整段 |
| LLM | `StreamingLlmEngine` | `OllamaLlmEngine` / `OpenAiLlmEngine`（local） | Ollama 本地 / OpenAI 兼容云端（API Key + SSE 流式） |
| TTS | `StreamingTtsEngine` | `SherpaTtsEngine`（local） / `EdgeTtsEngine`（云端） | vits 系离线合成（PCM16）/ Edge 朗读（MP3） |
| 音频 IO | — | `MicrophoneInput` / `SpeakerOutput`（core） | JDK javax.sound：麦克风帧流 / PCM16 播放 |
| 编解码 | `AudioEncoder` / `AudioDecoder` | `OpusEncoder` / `OpusDecoder`（codec） | libopus（JNA，native 自动加载）+ Ogg 封装写出 `.opus` |

## 项目结构

```
tela-fati
├── pom.xml                            # tela-fati-parent：只做聚合与插件版本管理
├── tela-fati-bom                      # 纯 BOM：只做依赖版本管理，无代码
├── tela-fati-core                     # 事件模型、引擎 SPI、Flow 工具、分句器，不依赖 Spring
├── tela-fati-vad                      # 语音活动检测（VAD）能力抽象
├── tela-fati-asr                      # 自动语音识别（ASR）能力抽象
├── tela-fati-llm                      # 大语言模型（LLM）能力抽象
├── tela-fati-tts                      # 语音合成（TTS）能力抽象
├── tela-fati-codec                    # 音频编解码：Opus（libopus JNA）+ Ogg 封装
├── tela-fati-local                    # 引擎实现：sherpa-onnx ×3 / Ollama / Edge TTS
├── tela-fati-spring-boot-starter      # 自动装配 + Pipeline 编排 + Realtime 服务端
└── tela-fati-examples                 # 可运行 Demo ×5 + Realtime 服务端入口
```

## 技术栈

- Java 17
- Maven 多模块（parent 聚合 + BOM 版本管理）
- Spring Boot 4.1.3（仅 starter 与 examples 引入 Spring）
- sherpa-onnx 2.0.3（经脚本安装，见下文）

## 快速开始

### 1. 构建

```bash
mvn clean install
```

### 2. 零依赖体验：Edge TTS（无需任何模型，需可访问 speech.platform.bing.com）

```bash
java -jar tela-fati-examples/target/tela-fati-examples-1.0-SNAPSHOT.jar `
  --tela.fati.demo.edge-tts=true `
  --tela.fati.demo.edge.output=edge-output.mp3
```

中文合成约 9 秒音频仅需几秒；音色用 `--tela.fati.demo.edge.voice=zh-CN-YunxiNeural` 切换。

### 3. 本地模型 Demo：VAD → ASR 闭环

sherpa-onnx 官方不在 Maven Central，先把 release 资产装进本地仓库：

```powershell
# 自动探测当前平台（win/linux/mac × x64/arm64）；也可显式指定：-Platform linux-x64
powershell -ExecutionPolicy Bypass -File scripts/install-sherpa-onnx.ps1
```

下载模型（[sherpa-onnx Releases](https://github.com/k2-fsa/sherpa-onnx/releases) 或
[snakers4/silero-vad](https://github.com/snakers4/silero-vad)），按如下目录放置：

```
<models>/
  silero_vad.onnx              # VAD 模型
  sense-voice/
    model.onnx                 # 或 model.int8.onnx（注意：勿用 LFS 指针文件）
    tokens.txt
```

```bash
java -jar tela-fati-examples/target/tela-fati-examples-1.0-SNAPSHOT.jar `
  --tela.fati.demo.vad-asr=true `
  --tela.fati.demo.models=<模型目录> `
  --tela.fati.demo.wav=<16kHz 单声道 16bit WAV>
```

控制台打印 VAD 切分出的每段语音的起止时间与识别文本。

### 4. 边想边说：LLM → 分句 → TTS

Ollama 流式对话（需本机运行 Ollama 且已 `ollama pull` 模型）：

```bash
java -jar tela-fati-examples/target/tela-fati-examples-1.0-SNAPSHOT.jar `
  --tela.fati.demo.llm=true `
  --tela.fati.demo.ollama.model=qwen2.5:7b
```

完整流水线（TTS 用 sherpa 需下载
[vits-melo-tts-zh_en](https://k2-fsa.github.io/sherpa/onnx/tts/pretrained_models/vits.html)
解压到 `<模型目录>/vits-melo-tts-zh_en/`）：

```bash
java -jar tela-fati-examples/target/tela-fati-examples-1.0-SNAPSHOT.jar `
  --tela.fati.demo.pipeline=true `
  --tela.fati.demo.models=<模型目录> `
  --tela.fati.demo.ollama.model=qwen2.5:7b `
  --tela.fati.demo.output=pipeline-output.wav
```

`--tela.fati.demo.output` 以 `.opus` 结尾时自动走 Opus 编码（重采样 48kHz → libopus → Ogg 封装），
体积约为 WAV 的 1/20，可直接用播放器打开。

句子在 LLM 流上实时切出，切出即合成：第一句的 TTS 早于 LLM 全部输出完成。

### 5. 语音对话：说 → 听 → 答 → 播报

模型目录（VAD + 流式 ASR + TTS 齐备）：

```
<models>/
  silero_vad.onnx
  streaming-zipformer-zh-14M/        # 流式 ASR:encoder/decoder/joiner + tokens.txt
  vits-melo-tts-zh_en/
```

文件代替麦克风（无头环境可用，回答写 WAV 不播放）：

```bash
java -jar tela-fati-examples/target/tela-fati-examples-1.0-SNAPSHOT.jar `
  --tela.fati.demo.voice-chat=true `
  --tela.fati.demo.models=<模型目录> `
  --tela.fati.demo.voice.input=wav `
  --tela.fati.demo.voice.wav=<16kHz 中文录音> `
  --tela.fati.demo.voice.play=false `
  --tela.fati.demo.ollama.model=qwen2.5:7b
```

真机对话（麦克风 + 扬声器，说“再见”结束）：

```bash
java -jar tela-fati-examples/target/tela-fati-examples-1.0-SNAPSHOT.jar `
  --tela.fati.demo.voice-chat=true `
  --tela.fati.demo.models=<模型目录> `
  --tela.fati.demo.voice.input=mic `
  --tela.fati.demo.ollama.model=qwen2.5:7b
```

TTS 换云端 Edge TTS（无需 vits 模型）：加 `--tela.fati.demo.voice.tts=edge`（MP3 经内置解码播放）。

### 6. OpenAI Realtime 兼容服务端：协议兼容 OpenAI，实现全本地

把 Tela Fati 变成 **OpenAI Realtime API 的自托管替代**：任何 realtime 兼容客户端
（OpenAI SDK、第三方语音应用）连接 `ws://<host>:8080/v1/realtime`，说标准 Realtime 协议，
背后是本地 VAD → ASR → LLM → TTS 管线（服务端 VAD、打断、多轮记忆全部生效）：

```bash
java -jar tela-fati-examples/target/tela-fati-examples-1.0-SNAPSHOT.jar `
  --spring.main.web-application-type=servlet `
  --tela.fati.realtime.enabled=true `
  --tela.fati.vad.model-path=<models>/silero_vad.onnx `
  --tela.fati.asr.model-dir=<models>/streaming-zipformer-zh-14M `
  --tela.fati.tts.model-path=<models>/vits-melo-tts-zh_en/model.onnx `
  --tela.fati.tts.tokens-path=<models>/vits-melo-tts-zh_en/tokens.txt `
  --tela.fati.tts.lexicon-path=<models>/vits-melo-tts-zh_en/lexicon.txt `
  --tela.fati.ollama.model=qwen2.5:7b
```

协议映射（GA 形状）：`session.update`(instructions→系统提示)、`input_audio_buffer.append`
(PCM16 24kHz，自动重采样进管线)、`response.cancel`；服务端回 `session.created/updated`、
`input_audio_buffer.speech_started/stopped`、`conversation.item.input_audio_transcription.completed`、
`response.created/output_audio.delta/response.done`(打断时 status=cancelled)、`error`。

可选鉴权：`--tela.fati.realtime.api-key=<key>`（客户端需带 `Authorization: Bearer <key>`）。

**v1 限制**：单并发会话（VAD 引擎单订阅，多路需引擎池化）；TTS 须 PCM16 输出
（Edge TTS 的 MP3 不适用，装配时明确报错）；暂不支持 `conversation.item.create` 文本输入
与输出 transcript 事件。

### 7. xiaozhi-esp32 协议服务端：ESP32 硬件的本地 Java 后端

[xiaozhi-esp32](https://github.com/78/xiaozhi-esp32) 固件的 WebSocket 协议服务端——
几十元的 ESP32 开发板刷 xiaozhi 固件、指向 Tela Fati，就是一个全本地 Java 后端的语音助手硬件
（Opus 双向编解码、服务端 VAD、打断、多轮记忆全部生效）：

```bash
java -jar tela-fati-examples/target/tela-fati-examples-1.0-SNAPSHOT.jar `
  --spring.main.web-application-type=servlet `
  --tela.fati.xiaozhi.enabled=true `
  --tela.fati.vad.model-path=<models>/silero_vad.onnx `
  --tela.fati.asr.model-dir=<models>/streaming-zipformer-zh-14M `
  --tela.fati.tts.model-path=<models>/vits-melo-tts-zh_en/model.onnx `
  --tela.fati.tts.tokens-path=<models>/vits-melo-tts-zh_en/tokens.txt `
  --tela.fati.tts.lexicon-path=<models>/vits-melo-tts-zh_en/lexicon.txt `
  --tela.fati.ollama.model=qwen2.5:7b
```

设备侧把 WebSocket URL 配为 `ws://<host>:8080/xiaozhi/v1/`（社区固件均支持自定义服务器）。
可选鉴权：`--tela.fati.xiaozhi.api-key=<token>`（校验设备握手 `Authorization` 头）。

三种 listen 模式全部支持：

| 模式 | 行为 | 打断 |
| --- | --- | --- |
| `manual`（按住说话） | listen start/stop 即语句边界，直连 ASR→LLM→TTS | `abort` 立即取消回答 |
| `auto`（半双工） | 服务端 VAD 切句；设备播放期停止录音 | 设备唤醒词 `abort`（两阶段：先停发，用户再开口时 VAD 取消管线） |
| `realtime`（全双工） | 服务端 VAD 切句；播放期上行不断 | **服务端 VAD 原生 barge-in**（需设备 AEC，xiaozhi 板载 AFE） |

下行音频为 24kHz Opus 60ms 帧，按 55ms 节奏逐帧下发（匹配 ESP32 播放缓冲）；
`stt` 文本与 `llm` 情感（启发式）同步下发供设备屏幕显示。

**服务端唤醒词（realtime 模式）**：配置 KWS 模型后，设备进入 realtime 监听时服务端先守门——
语音只过唤醒词检测、不触发识别，命中后才进入对话；对话静默超时自动回到待唤醒。

```bash
--tela.fati.wake-word.model-dir=<models>/sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01-mobile
--tela.fati.wake-word.keywords-file=<path>/keywords.txt   # 缺省用模型目录的 keywords.txt
--tela.fati.wake-word.session-timeout-seconds=30
```

（唤醒词守卫为通用组件，仅 xiaozhi 的 realtime 模式接入；`llm` 情感由可替换的
`EmotionResolver` 提供，默认关键词共情，可注入自定义 Bean 换成 LLM 判别。）

唤醒词格式为音素序列 + `@显示文本`，例如 `x iǎo ài t óng x ué @小爱同学`
（音素取自模型 `tokens.txt`）。中文 KWS 模型下载：
[sherpa-onnx kws-models](https://github.com/k2-fsa/sherpa-onnx/releases/tag/kws-models)。

**v1 限制**：与 Realtime 服务端共享单会话守卫（同一时刻仅一条语音会话，两个端点不可同时占用）；
无 OTA/激活 HTTP 端点（设备需直接配 WS URL）；无 `tts sentence_start` 与 MCP 物联网；
`llm` 情感为基于用户话语的启发式（精确的回答情感需管线暴露文本流）。

## 在你的项目中使用

import BOM（统一管理全部模块与 Spring Boot 依赖版本）：

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>io.github.lincanyitse</groupId>
            <artifactId>tela-fati-bom</artifactId>
            <version>1.0-SNAPSHOT</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>
```

Spring Boot 应用引入 starter：

```xml
<dependency>
    <groupId>io.github.lincanyitse</groupId>
    <artifactId>tela-fati-spring-boot-starter</artifactId>
</dependency>
```

starter 自动装配 `StreamingLlmEngine`、`StreamingTtsEngine` 并编排为 `TelaFatiPipeline`
（均为 `@ConditionalOnMissingBean`，可自行覆盖；未引入 `tela-fati-local` 时自动跳过）：

```yaml
tela:
  fati:
    ollama:
      base-url: http://localhost:11434   # Ollama 服务地址
      model: qwen2.5:7b                  # 模型名
    llm:
      provider: ollama                   # ollama（默认）或 openai（OpenAI 兼容云端）
      # base-url: https://api.deepseek.com   # provider=openai 时生效，缺省 api.openai.com
      # api-key: sk-xxx
      # model: deepseek-chat               # provider=openai 缺省 gpt-4o-mini
    tts:
      provider: local                    # local（sherpa-onnx，需模型）或 edge（云端 Edge TTS）
      model-path: D:/models/vits-melo-tts-zh_en/model.onnx
      tokens-path: D:/models/vits-melo-tts-zh_en/tokens.txt
      lexicon-path: D:/models/vits-melo-tts-zh_en/lexicon.txt
      # voice: zh-CN-XiaoxiaoNeural      # provider=edge 时生效
    vad:
      model-path: D:/models/silero_vad.onnx   # 配置即装配 VAD
    asr:
      provider: streaming                # streaming（流式 zipformer）或 offline（SenseVoice）
      model-dir: D:/models/streaming-zipformer-zh-14M
```

starter 装配 `StreamingVadEngine`、`AsrEngine`、`StreamingLlmEngine`、`StreamingTtsEngine`
与两个编排 Bean：`TelaFatiPipeline`（文本进、音频出）和 `VoicePipeline`（帧流进、音频出，
四引擎齐备时装配；均为 `@ConditionalOnMissingBean`，未引入 `tela-fati-local` 时自动跳过）。
注入 `VoicePipeline` 即可构建自己的语音助手界面：

```java
@Autowired
VoicePipeline voice;

// 麦克风帧流 → 回答音频流；onUserText 回调拿到识别文本
List<byte[]> answer = FlowCollectors.collectList(
    voice.listenAndRespond(micFrames, text -> log.info("用户说：{}", text)));

// 可打断全双工 + 多轮记忆
ChatSession session = new ChatSession(llm, "你是一个简洁的语音助手", 10);
VoicePipeline duplex = new VoicePipeline(vad, asr, llm, tts, session);
duplex.listenAndRespond(micFrames, new VoicePipeline.Callbacks(
    text -> log.info("用户说：{}", text),
    () -> speaker.stopPlayback()          // 用户开口,停止当前播报
));
```

### Demo 参数速查

| 属性 | 默认 | 说明 |
| --- | --- | --- |
| `tela.fati.demo.vad-asr` | `false` | 开启 VAD→ASR 闭环 Demo |
| `tela.fati.demo.llm` | `false` | 开启 Ollama 流式对话 Demo |
| `tela.fati.demo.pipeline` | `false` | 开启边想边说流水线 Demo |
| `tela.fati.demo.edge-tts` | `false` | 开启 Edge TTS Demo |
| `tela.fati.demo.models` | — | 模型根目录（三个本地模型 Demo 共用） |
| `tela.fati.demo.wav` | — | VAD→ASR 输入录音（16kHz 单声道 16bit WAV） |
| `tela.fati.demo.ollama.base-url` | `http://localhost:11434` | Ollama 地址 |
| `tela.fati.demo.ollama.model` | `qwen2.5:7b` | Ollama 模型 |
| `tela.fati.demo.prompt` | 内置中文多句 | llm / pipeline Demo 的提问 |
| `tela.fati.demo.output` | `pipeline-output.wav` | pipeline 输出 WAV 路径 |
| `tela.fati.demo.edge.text` / `.voice` / `.output` | 见 `application.yml` | Edge TTS 参数 |

## 二次开发

**实现自定义引擎**：实现对应能力的接口即可，例如接入自家 TTS：

```java
public final class MyTtsEngine implements StreamingTtsEngine {
    @Override
    public Flow.Publisher<byte[]> synthesizeStream(String text, Map<String, Object> options) {
        // 返回音频块流（PCM16 或你的格式，自行与消费方约定）
    }
    @Override
    public byte[] synthesize(String text, Map<String, Object> options) {
        // 非流式；留空可用 default 桥接（收集流）
    }
    // name() / isRunning() / close()
}
```

声明为 Bean 即自动接入 Pipeline（`@ConditionalOnMissingBean` 让位于你的实现）。

**事件与流约定**：

- 事件基类 `TelaFatiEvent`（`EventType` + 时间戳）；文本类事件实现 `TextEvent`（`TranscriptEvent`、`LlmDeltaEvent`）
- 流式接口基于 JDK `Flow.Publisher`，core 提供 `FlowPublishers.fromIterable` 与 `FlowCollectors.collectList` 两个零依赖工具
- 当前实现的背压约定为无界请求转发（订阅即 `request(Long.MAX_VALUE)`），精细背压留待 Pipeline 演进

**已知限制**：

- sherpa-onnx 的 native jar 按平台分发，由 `tela-fati-local` 的 OS 条件 profile 自动选择
  （win/linux/mac × x64/arm64 开箱即用）；`tela-fati-examples` 的 fat jar 默认只含当前平台 native，
  需要单 jar 全平台运行用 `mvn package -Pall-natives`（实测约 75MB，含 6 平台 native）
- `model.int8.onnx` 若来自 GitHub 发布包，注意可能是 LFS 指针文件（约 133 字节），请改用完整 `model.onnx`
- Edge TTS 走微软云端，长文本受服务侧速率限制；生产使用请遵守微软服务条款
- 编解码选型：只做 Opus（语音标配）；Speex 已被 Opus 取代不再封装；MP3 仅解码（jlayer，编码需 libmp3lame 价值低不做）
- `opus-java-natives` 1.1.1 不含 darwin-aarch64：Apple Silicon 上 Opus 编解码不可用（单测自动跳过）；
  如需支持可自行 `brew install opus` 并让 JNA 从系统路径加载，或等待上游更新

## 路线图

- [x] 多模块骨架、core（事件/SPI/Flow 工具/分句器/音频 IO）
- [x] 四能力流式 + 非流式双接口
- [x] sherpa-onnx VAD（流式）/ TTS（vits）适配
- [x] 流式 ASR（streaming-zipformer，段内 partial 渐进）与离线 ASR（SenseVoice）
- [x] Ollama 流式 LLM、Edge TTS（云端）
- [x] `TelaFatiPipeline` 边想边说编排 + `VoicePipeline` 语音对话编排
- [x] Spring Boot 自动装配（VAD/ASR/LLM/TTS + 两条 Pipeline）
- [x] Opus 编解码（libopus JNA + Ogg 封装，`tela-fati-codec`）与 PCM 重采样
- [x] 全平台 native 自动选择（win/linux/mac × x64/arm64，CI 三平台矩阵）
- [x] OpenAI 兼容云端 LLM（API Key 透传，DeepSeek/通义/Kimi 等即配即用）
- [x] 多轮对话记忆（`ChatSession`：system + 历史 + 轮次截断）
- [x] 全双工对话（barge-in：开口即打断播报，`VadEvent` 即时事件流）
- [x] OpenAI Realtime API 兼容服务端（`/v1/realtime`，本地引擎驱动，协议兼容 OpenAI）
- [x] xiaozhi-esp32 协议服务端（`/xiaozhi/v1/`，ESP32 硬件的本地 Java 后端，Opus 双向 + 三种 listen 模式）
- [x] 服务端唤醒词（sherpa-onnx KeywordSpotter，xiaozhi realtime 模式守门 + 静默超时）
- [ ] 更多 provider（云端 ASR）与发布 Maven Central

## 许可证

[Apache License 2.0](LICENSE)。第三方依赖许可：sherpa-onnx / opus-java / Spring（Apache-2.0）；
jlayer（LGPL-2.1，仅 examples 使用，不进入发布库的依赖链）。
