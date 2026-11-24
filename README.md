# Tela Fati

可组合的 VAD / ASR / LLM / TTS 工具集（Java），provider 无关，二次开发友好。

## 项目结构

```
tela-fati
├── pom.xml                            # tela-fati-parent：只做聚合与插件版本管理
├── tela-fati-bom                      # 纯 BOM：只做依赖版本管理，无代码
├── tela-fati-core                     # 最基础的接口、事件模型，不依赖 Spring
├── tela-fati-vad                      # 语音活动检测（VAD）能力抽象
├── tela-fati-asr                      # 自动语音识别（ASR）能力抽象
├── tela-fati-llm                      # 大语言模型（LLM）能力抽象
├── tela-fati-tts                      # 语音合成（TTS）能力抽象
├── tela-fati-local                    # 本地推理适配器：sherpa-onnx / Ollama
├── tela-fati-spring-boot-starter      # Spring Boot 自动装配，引入 Spring 依赖
└── tela-fati-examples                 # 可运行的 Demo，依赖 starter
```

## 模块职责

| 模块 | 职责 |
| --- | --- |
| `tela-fati-parent` | 聚合全部模块；插件版本管理（compiler / jar / spring-boot-maven-plugin） |
| `tela-fati-bom` | 统一管理系统内全部模块及 Spring Boot 的依赖版本 |
| `tela-fati-core` | 事件模型（`TelaFatiEvent` / `EventType`）与引擎 SPI（`TelaEngine`），零第三方依赖 |
| `tela-fati-vad` / `tela-fati-asr` / `tela-fati-llm` / `tela-fati-tts` | 各能力模块的抽象接口，依赖 core |
| `tela-fati-local` | sherpa-onnx（VAD/ASR/TTS）、Ollama（LLM）本地推理适配实现 |
| `tela-fati-spring-boot-starter` | 自动装配各引擎，让 Spring Boot 用户零配置接入 |
| `tela-fati-examples` | 可运行 Demo，演示 starter 接入方式 |

## 技术栈

- Java 17
- Maven 多模块
- Spring Boot 4.1.3（仅 `tela-fati-spring-boot-starter` 与 `tela-fati-examples` 引入 Spring）

## 构建

```bash
mvn clean install
```

## 运行 VAD → ASR 闭环 Demo

sherpa-onnx 官方不在 Maven Central 发布，需先把 release 资产装进本地仓库：

```powershell
# 下载并安装 sherpa-onnx-jvm + win-x64 native（其他平台用 -Platform linux-x64 等）
powershell -ExecutionPolicy Bypass -File scripts/install-sherpa-onnx.ps1
```

下载模型（[sherpa-onnx Releases](https://github.com/k2-fsa/sherpa-onnx/releases)），按如下目录结构放置：

```
<models>/
  silero_vad.onnx            # VAD 模型
  sense-voice/
    model.onnx               # 或 model.int8.onnx
    tokens.txt
```

运行（fat jar 内含 onnxruntime 原生库，体积较大）：

```bash
java -jar tela-fati-examples/target/tela-fati-examples-1.0-SNAPSHOT.jar `
  --tela.fati.demo.vad-asr=true `
  --tela.fati.demo.models=<模型目录> `
  --tela.fati.demo.wav=<16kHz 单声道 16bit WAV>
```

控制台将打印 VAD 切分出的每段语音的起止时间与识别文本。

## 运行 LLM / 边想边说 Demo

Ollama（OpenAI 兼容接口）流式对话：

```bash
java -jar tela-fati-examples/target/tela-fati-examples-1.0-SNAPSHOT.jar `
  --tela.fati.demo.llm=true `
  --tela.fati.demo.ollama.model=qwen2.5:7b
```

Edge TTS（微软 Edge 朗读云端 TTS，无需模型，需可访问 speech.platform.bing.com）：

```bash
java -jar tela-fati-examples/target/tela-fati-examples-1.0-SNAPSHOT.jar `
  --tela.fati.demo.edge-tts=true `
  --tela.fati.demo.edge.voice=zh-CN-XiaoxiaoNeural `
  --tela.fati.demo.edge.output=edge-output.mp3
```

LLM → 分句 → TTS 的边想边说流水线（TTS 模型：`vits-melo-tts-zh_en`，
解压到 `<模型目录>/vits-melo-tts-zh_en/`，下载见
[sherpa-onnx TTS 模型](https://k2-fsa.github.io/sherpa/onnx/tts/pretrained_models/vits.html)）：

```bash
java -jar tela-fati-examples/target/tela-fati-examples-1.0-SNAPSHOT.jar `
  --tela.fati.demo.pipeline=true `
  --tela.fati.demo.models=<模型目录> `
  --tela.fati.demo.ollama.model=qwen2.5:7b `
  --tela.fati.demo.output=pipeline-output.wav
```

## 在你的项目中使用

先 import BOM（统一管理 Tela Fati 各模块与 Spring Boot 依赖版本）：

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

Spring Boot 应用再引入 starter（版本由 BOM 管理）：

```xml
<dependency>
    <groupId>io.github.lincanyitse</groupId>
    <artifactId>tela-fati-spring-boot-starter</artifactId>
</dependency>
```

starter 会自动装配 `StreamingLlmEngine`（Ollama）、`StreamingTtsEngine`（sherpa-onnx，需配置模型路径）
并编排为 `TelaFatiPipeline`；未引入 `tela-fati-local` 时自动跳过引擎装配。配置示例：

```yaml
tela:
  fati:
    ollama:
      base-url: http://localhost:11434
      model: qwen2.5:7b
    tts:
      provider: local            # local（sherpa-onnx，需模型）或 edge（云端 Edge TTS）
      model-path: D:/models/vits-melo-tts-zh_en/model.onnx
      tokens-path: D:/models/vits-melo-tts-zh_en/tokens.txt
      lexicon-path: D:/models/vits-melo-tts-zh_en/lexicon.txt
      # voice: zh-CN-XiaoxiaoNeural   # provider=edge 时生效
```

## 当前进度

- [x] 多模块 Maven 骨架（parent 聚合 + bom + 8 个模块）
- [x] core：事件模型、引擎 SPI（`TelaEngine`）、`SpeechSegment`、`Flow.Publisher` 工具
- [x] VAD / ASR / LLM / TTS 流式与非流式双接口（`XxxEngine` / `StreamingXxxEngine`）
- [x] tela-fati-local：sherpa-onnx VAD（流式）与 ASR（SenseVoice，非流式）适配
- [x] examples：VAD → ASR 闭环 Demo（WAV 输入）
- [x] tela-fati-local：Ollama 流式 LLM（OpenAI 兼容接口，JDK HttpClient + SSE，零额外 HTTP 依赖）
- [x] tela-fati-local：sherpa-onnx TTS（Vits 系，离线生成 + 回调分块）
- [x] tela-fati-local：Edge TTS（微软 Edge 朗读云端 TTS；Sec-MS-GEC v2 令牌逐位对齐 Python 端 edge-tts，WebSocket + SSML，输出 MP3）
- [x] core：SentenceSplitter 分句器（标点边界 + 超长强制切分）
- [x] starter：TelaFatiPipeline 编排（LLM 增量 → 分句 → 逐句 TTS，边想边说）
- [x] examples：LLM 对话 Demo、边想边说 Pipeline Demo（输出 WAV）
- [x] Spring Boot 自动装配（`TelaFatiProperties` + 条件装配引擎 Bean + `TelaFatiPipeline`）
