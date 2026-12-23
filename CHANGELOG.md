# 更新日志（CHANGELOG）

本项目遵循 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/) 的记录风格，版本号遵循语义化版本（SemVer）。

## [Unreleased]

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
