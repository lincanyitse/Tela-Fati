# CLAUDE.md — Tela Fati 自研版协作手册

本文件面向在本仓库工作的 AI 助手与开发者。动手前先读完「铁律」与「模块边界」，避免把已修掉的坑重新引入。

## 项目定位

参考 `lincanyitse/Tela-Fati` 的思路完全自研重写的语音工具集：**自研 C wrapper（`native/` -> `tela_audio`）+ JNA Direct Mapping** 封装 Opus、MP3、Speex、SpeexDSP（重采样/降噪/AGC/VAD）与 libsoxr（PCM 采样率转换），上层提供 VAD / ASR / LLM / TTS SPI、语音全双工流水线与 OpenAI Realtime / xiaozhi-esp32 双协议 WebSocket 服务端。

- Java 基线：**Java 21**（`maven.compiler.release=21`，本机可用 JDK 25 编译）。
- Spring Boot：**4.1.3**（Tomcat 11，**Jackson 3**，但协议 JSON 统一走自研 `io.github.lincanyitse.telafati.json.Json`，不引 Jackson）。
- groupId / 根包名：`io.github.lincanyitse`（保持不变）。

## 常用命令

本机 Windows 环境参考（**不要把本机专有路径写死进代码或脚本通用分支**）：
- JDK：`JAVA_HOME=C:\tools\jdk-25`
- w64devkit（gcc / cmake / ninja / make）：`C:\tools\w64devkit`（不在 PATH 时 `scripts/build-native.sh` 与 `scripts/build-native.ps1` 会自动探测，或用环境变量 `W64DEVKIT_HOME` 指定）
- Maven：直接用仓库自带 `./mvnw`（`mvnw.cmd`），`only-script` 模式，无需 wrapper jar。

```bash
# 1. 构建原生 C wrapper 并运行 test_ta（Windows Git Bash / Linux / macOS）
bash scripts/build-native.sh
# Windows 纯 PowerShell（无需 Git Bash）：
powershell -ExecutionPolicy Bypass -File scripts/build-native.ps1

# 2. 安装 sherpa-onnx jar 到本地 Maven 仓库（不在 Maven Central；参数 auto|all|win-x64|...）
bash scripts/install-sherpa-onnx.sh auto

# 3. 格式化（改完 Java / pom.xml 必跑）
./mvnw -B -ntp spotless:apply

# 4. 提交前完整门禁（含 release 21 编译、130+ JUnit 测试、Spotless check、Checkstyle check）
export JAVA_HOME='C:\tools\jdk-25'   # 本机示例
./mvnw -B clean verify

# 5. 单独跑某个模块测试 / 文档检查
./mvnw -B -pl tela-fati-codec -am test
bash scripts/check-docs.sh

# 5b. 由 6 平台原生库目录打包并自检 6 个平台 classifier jar + all jar（加 --install 装进本地仓库）
bash scripts/package-native-classifiers.sh <dist目录> [--install]

# 6. 零模型零网络编解码演示（需 native 已构建或 codec jar 内嵌 native）
java --enable-native-access=ALL-UNNAMED \
  -jar tela-fati-examples/target/tela-fati-examples-1.0.0-rc1.jar \
  --tela.fati.demo.codec=true
```

日常迭代用 `./mvnw test` 保持快速；**交付或提交前必须 `./mvnw clean verify` 全绿**。仅跑 `mvn test` 不会触发 Spotless/Checkstyle。

CI 发布：`.github/workflows/build.yml` 在 `main` 的 push/PR 跑三平台门禁；`.github/workflows/release.yml` 在推送 `v*` tag（或手动填已有 tag `workflow_dispatch`）时在 **6 个原生架构 runner**（含 `ubuntu-24.04-arm`、`windows-11-arm`）原生编译并运行 `test_ta` 产出原生 zip 与 `<platformId>/<lib>`，再在 `ubuntu-latest` 跑全量 `clean verify` 后由 `scripts/package-native-classifiers.sh` 打 6 个平台 classifier jar 与 `all` uber jar，组装全平台 `-all` 示例 fat jar，**隔离实测加载冒烟通过后**用 `gh release create --verify-tag` 发布（带 `-` 的 tag 自动标 prerelease，不覆盖已存在 Release；日常 `build.yml` 仍为 3 平台省分钟）。详见 `docs/build-and-packaging.md`「通过 Tag 自动发布 Releases」。

## 目录职责与模块依赖边界

```text
native/                       自研 C wrapper：include/tela_audio.h 是唯一 ABI 契约，src/ 各模块实现，tests/test_ta.c 原生测试
deps.env                      第三方 C 依赖版本唯一数据源（CMake 读取，禁止在 CMake 中另写硬编码版本号）
native/cmake/deps.sha256      第三方归档 SHA256 强制白名单（缓存与下载都校验）
config/checkstyle/            Checkstyle 规则与精确豁免清单（suppressions.xml）
scripts/                      build-native(.sh/.ps1，PS1 支持 -Arch)、install-sherpa-onnx(.sh/.ps1)、package-native-classifiers.sh、check-docs.sh
tela-fati-bom/                依赖坐标统一管理（含 sherpa 各平台 native jar 坐标）
tela-fati-core/               引擎基接口 TelaEngine、事件模型（含 ToolCallEvent）、PCM/WAV、麦克风/扬声器、Flow 工具、SentenceSplitter、Json
tela-fati-mqtt/               自研纯 JDK MQTT 3.1.1 编解码（mqtt.codec）+ 内嵌 Broker（mqtt.broker，内存持久会话 + 在途指数退避重试）+ 客户端（mqtt.client）
tela-fati-vad/                VadEngine / StreamingVadEngine / KeywordSpotter SPI、内置零模型 AdaptiveVadEngine
tela-fati-asr/                AsrEngine / StreamingAsrEngine SPI（纯接口）
tela-fati-llm/                LlmEngine / StreamingLlmEngine SPI（纯接口）
tela-fati-tts/                TtsEngine / StreamingTtsEngine SPI（纯接口）
tela-fati-rag/                EmbeddingEngine / VectorStore / Reranker / KnowledgeBase SPI + TextChunker / KeywordIndex / InMemoryVectorStore / HybridKnowledgeBase / WeightedReranker（零第三方依赖）
tela-fati-codec/              JNA 绑定、NativeAudio 加载器、Opus/MP3/Speex/WAV、重采样、预处理、Ogg 封装解封装
tela-fati-local/              本地/HTTP 引擎实现：sherpa-onnx VAD/ASR/TTS/KWS、Ollama、OpenAI 兼容 LLM、Edge TTS、PcmTtsEngine
tela-fati-spring-boot-starter/ 自动装配、ChatSession、TelaFatiPipeline、VoicePipeline、WakeWordGate、Realtime 与 Xiaozhi 协议端点
tela-fati-examples/           6 个 CommandLineRunner 演示与 Spring Boot fat jar
```

**依赖铁律**：
- `core`、`vad`、`asr`、`llm`、`tts`、`rag`、`mqtt`：**零第三方运行时依赖**（测试依赖仅 JUnit；不允许引 Spring、Jackson、JNA；`mqtt` 不引 Netty/Lombok/slf4j，日志用 `System.Logger`，只做 MQTT 3.1.1 level 4）。
- `codec`：仅依赖 `core` + `net.java.dev.jna:jna`。
- `local`：依赖 SPI + `codec` + `sherpa-onnx-jvm`（及按 OS profile 引入的 sherpa native jar）；HTTP 一律用 JDK `java.net.http.HttpClient`（SSE 用 `BodyHandlers.ofInputStream`），**不引第三方 HTTP 客户端，不引 Jackson**。JSON 用 `Json`。
- `starter`：依赖 Spring Boot starter（`spring-boot-starter-websocket` 可传递 `webmvc`），`local` 与 `mqtt` 为 optional（通过 `@ConditionalOnClass(name = ...)` 字符串保护条件装配；涉及 optional 模块的 `@Bean` 返回 Spring 接口类型如 `SmartLifecycle`，配置类字段/构造器/`@Bean` 方法签名零 optional 类型）。协议 JSON 仍走自研 `Json`。
- 响应式统一用 JDK `java.util.concurrent.Flow.Publisher`（不用 Reactor/RxJava），工具类 `FlowPublishers` / `FlowCollectors`。

## C ABI 与 JNA 铁律（改 native 必看）

1. **唯一契约与双向同步**：`native/include/tela_audio.h` 与 `tela-fati-codec/.../nativeapi/TelaAudioLibrary.java` 必须一一对应。增删函数或枚举后两边同步修改，并在 `native/tests/test_ta.c` 加测试。
2. **ABI 版本号**：改变导出函数签名、参数语义或结构布局等不兼容变更，必须同步递增 C 侧 `TA_ABI_VERSION`（`native/include/tela_audio.h`）与 Java 侧 `TelaAudioLibrary.ABI_VERSION`（及 `ABI_VERSION_HEX`）。`NativeAudio.ensureLoaded()` 启动时强校验二者相等。
3. **Direct Mapping 命名约束**：`TelaAudioLibrary` 的方法名就是 C 导出符号名（`ta_*` 下划线），不能改成 Java 驼峰！Checkstyle 已在 `suppressions.xml` 里仅对 `TelaAudioLibrary.java` 豁免 `MethodName`/`ParameterName`——不要扩大豁免范围。
4. **符号导出**：只导出 `ta_*` 前缀符号（CMake 从 `tela_audio.h` 正则生成 `.def` / Linux version-script / macOS exported_symbols_list；第三方静态库符号全部隐藏）。不要往 `tela_audio.h` 塞内部函数声明。库内部链接时需 `TA_BUILDING_LIBRARY`（CMake 已配置）。
5. **PCM 长度单位统一**：所有 `ta_*` PCM 接口的 `in_samples` / `out_samples` / `out_capacity` 都是 **int16 采样值总个数（帧数 × 声道数）**，不是字节数，也不是单声道帧数！只有编码包、字节流（MP3 压缩字节、Ogg、header）参数才是字节数。Java 层 `byte[] pcm16Le` 为小端 2 字节采样，`Pcm16` 负责与 `short[]` 互转。
6. **句柄生命周期**：`ta_create(codec, dir, &h)` -> `ta_set_int`/`ta_set_data` -> `ta_open` -> 编解码/处理 -> `ta_destroy`。C 层对句柄做 magic 校验并区分类型（codec 句柄与 resampler 句柄不可混用），`ta_destroy(NULL)` 安全。Java 包装类一律实现 `AutoCloseable` 并在包装类内持有 `Pointer` 与 `closed` 幂等保护，`close()` 多次调用不得崩溃。
7. **流式内部缓冲**：`ta_decode_stream`（MP3/minimp3）与 `ta_process_pcm`（SpeexDSP 预处理）内部带 FIFO/帧对齐缓冲，不会返回未完整帧；`ta_resampler_process` 消费全部输入到内部 `out_ready` 队列，`ta_resampler_flush` 排空滤波器尾部。Java 层注意按需 `ta_read_pcm` 排空（参考 `PcmPreprocessor` / `Mp3Decoder`），结束流式重采样必须调 `flush()`。
8. **Opus PLC / FEC**：`ta_decode_packet` 传 `data=NULL, size=0` 触发 PLC（输出长度由 `out_capacity` 推导）；FEC 用独立 `ta_decode_fec(handle, nextPacket, ...)`。Opus 编码输入帧长必须是合法帧长（2.5ms 的整数倍且符合 opus 允许集合，推荐用 `OpusEncoder` builder 计算），Ogg 封装的 `preSkip` 用 `OpusEncoder.lookahead48k()`（或 `lookaheadInputSamples()` 按采样率换算，Ogg 内固定 48kHz 时间基）。
9. **错误传播**：C 函数返回 `TA_OK(0)` 或非 0 错误码，细节写 `ta_last_error(handle)`（或 `ta_resampler_last_error`）。Java 统一经 `NativeAudio.check(rc, handle, op)` 抛 `AudioCodecException`（携带 `errorCode()`），不要吞错误或只打印日志。

### 已踩过的 C 层坑（禁止回退）
- **LAME 单声道编码**：单声道必须调用 `lame_encode_buffer(gfp, pcm, NULL, perChSamples, out, outCap)`，**禁止**对单声道调用 `lame_encode_buffer_interleaved`（它硬编码交错步长 2，会把单声道读成交错立体声导致音调翻倍，参考实现 `audio-codec-api` 也有此 bug）。关闭 LAME 自动 ID3/VBR tag（`write_id3tag_automatic=0`、`bWriteVbrTag=0`）。
- **minimp3 小块喂入**：不能直接裸循环调 `mp3dec_decode_frame` 喂任意小切片（lookahead 不足时 `mp3d_find_frame` 返回消耗全部字节导致丢帧）。必须保留自研 `l3_frame_bytes()` + `mp3_dec_pump()` 的“完整帧才解码”逻辑，半帧留在 `TaByteFifo`。
- **Speex 宏前缀**：`speex_resampler.h` 要求 `RANDOM_PREFIX=tela_sp`；SpeexDSP 用 `USE_SMALLFT`；MSVC 用 `USE_ALLOCA`，GCC 用 `VAR_ARRAYS`。`ta_util.c` TLS 用 `__thread`（MinGW 对 `static __declspec(thread)` 有告警）。
- **Speex 生成类型头**：非 Windows/Apple 平台的 `speex_types.h` / `speexdsp_types.h` 会 `#include "speex_config_types.h"` / `"speexdsp_config_types.h"`。生成头在 `_deps/gen/include/speex`，`ta_speex` / `ta_speexdsp` 必须把该目录加入 include 路径。Windows 走 `_WIN32` 分支不包含这些头，本机编过不能代表 Linux。
- **Windows ARM64 与 MSVC 链接**：Windows ARM64 原生库必须用 MSVC（`Visual Studio 17 2022 -A ARM64`，`build-native.ps1 -Arch ARM64`）而非 w64devkit（MinGW 三元组为 x86_64 只能产 x64 DLL）；GNU 链接参数（如 `-Wl,--exclude-libs,ALL`）在 `CMakeLists.txt` 中必须包在 `if(MINGW)` 下不能写 `if(WIN32)`。
- **CMake 4.x 兼容**：不要删掉 `ThirdParty.cmake` 中的 `CMAKE_POLICY_VERSION_MINIMUM=3.5` 与 MinGW 编译器探测绕过参数（`scripts/build-native` 已传 `-DCMAKE_C_COMPILER_WORKS=TRUE -DCMAKE_C_COMPILER_ID=GNU`）。soxr 必须用追加（APPEND）方式把其 `cmake/Modules` 加入 `CMAKE_MODULE_PATH`，不能覆盖。

## Native 加载与平台标识规范

- `NativeAudio.platformId()` 输出：`windows-x86_64`、`windows-aarch64`、`linux-x86_64`、`linux-aarch64`、`osx-x86_64`、`osx-aarch64`（**注意与 sherpa 的 `win-x64` / `osx-arm64` 命名不同**，不要混用）。
- 动态库文件名：Windows `tela_audio.dll`、Linux `libtela_audio.so`、macOS `libtela_audio.dylib`。
- JAR 内资源路径：`/native/<platformId>/<libFileName>`，由 `tela-fati-codec/pom.xml` 的 OS/arch profile 从 `native/build/` 复制进 JAR；把 maven-resources-plugin 的 `<failOnError>false</failOnError>` 保留（纯 Java CI/无 native 机器仍能编译测试非 native 模块）。
- `NativeAudio` 五步查找顺序（命中即止）：`-Dtela.audio.native.path` -> `-Dtela.audio.native.dev.dir` -> 从 `user.dir` 向上找 `native/build[/Release]`（最多 5 级）-> JAR 资源解压到 `${java.io.tmpdir}/tela-audio-native/<ABI_VERSION_HEX>/<contentHash>/<platformId>/`（原子 move + PID 临时文件防并发踩踏）-> `System.loadLibrary("tela_audio")`。新增加载逻辑保持这五步顺序与语义。
- JNA 需要 JVM 允许本地访问：Surefire 已配 `--enable-native-access=ALL-UNNAMED`（`.mvn/jvm.config` 也配了 Maven 自身进程）。独立运行 fat jar 时建议加 `--enable-native-access=ALL-UNNAMED`。
- 本机用 JDK 25（JDK 23+ 通用规则）编译 `release 21` 时 javac 默认不执行 classpath 上的注解处理器：`spring-boot-configuration-processor` 已显式声明在 `tela-fati-spring-boot-starter/pom.xml` 的 `<annotationProcessorPaths>` 中（不要删，否则 `spring-configuration-metadata.json` 静默缺失，`ConfigurationMetadataTest` 会拦截）。写/改 Javadoc 后避免裸 `<`（泛型写 `{@code ...}`），可用 JDK `javadoc -private -Xdoclint:html,reference,syntax` 校验注释语法与 `{@link}` 引用。

## 语音流水线与协议约定

- `TelaFatiPipeline`：LLM 流式文本 -> `SentenceSplitter` 分句（共享实现 `SentenceSpeech`）-> TTS 合成 -> `Flow.Publisher<byte[]>`；`speakEvents(llmEvents, ttsOptions, eventListener)` 额外把 `ToolCallEvent` 等非文本事件透传给监听器供协议端点使用。`SentenceSplitter` 负责中文/英文句末切分、小数点保护、闭引号归属、`hasSpeakableChar` 过滤（不得输出纯标点句子）、超长软切。修改分句规则必须同步更新 `SentenceSplitterTest`。
- `VoicePipeline` 全双工：`listenAndRespond(publisher, Callbacks)` 中 ASR/LLM/TTS 在专用工作线程执行，不阻塞 VAD 输入线程；`SPEECH_START` 触发打断并递增 `DuplexSession` 代际 token（generation），旧代际迟到的音频与回调一律丢弃；`onResponseEnd` 每次回答**严格只触发一次**。
- `WakeWordGate`：只在 realtime（唤醒门控）模式拦截未命中关键词的音频；`conversing=true` 时抑制回待唤醒超时；关闭必须幂等并调用 `KeywordSpotter.close()`。
- 协议端点：
  - OpenAI Realtime：`/v1/realtime`，`tela.fati.realtime.enabled=true` 且四引擎齐备。音频固定 24kHz PCM16（上行经 `AudioResampler` 转 16kHz），下行事件为 **`response.output_audio.delta`**（不要写成旧 beta 名 `response.audio.delta`）。默认 `server_vad` 走常驻 `VoicePipeline` 自动切句；支持 `turn_detection`（GA `session.audio.input.turn_detection` 与 beta `session.turn_detection` 双路径，区分显式 null 与未提供键）切手动模式、`input_audio_buffer.commit`/`clear`、`response.create`（与 commit 共用串行 `requestExecutor` 队列保证先识别后快照上下文）、`conversation.item.create`（`message`/`function_call_output`）、`tools`（Realtime 扁平自动转 Chat Completions 嵌套，工具结果与 assistant `tool_calls` 入上下文）与 function calling 事件；`response.cancel` 立即在调用线程取消并靠 `completeResponseLocked` 原子认领保证每次回答 `response.done` **严格一次**。鉴权 `Authorization: Bearer <api-key>`。
  - 工具事件 `ToolCallEvent`（`EventType.TOOL_CALL`，不实现 `TextEvent`）：当前由 `OpenAiLlmEngine` 聚合 `delta.tool_calls` 后一次性发出，`options` 支持 `tools`/`tool_choice`/`images` 与 `prompt=null` 纯上下文续轮；`AnthropicLlmEngine`/`OllamaLlmEngine` 未接 `ToolCallEvent`。
  - xiaozhi-esp32 WS：`/xiaozhi/v1/`（带尾斜杠），`tela.fati.xiaozhi.enabled=true` 且四引擎齐备。文本帧走 `XiaozhiProtocol`（`hello`/`listen`/`abort`/`goodbye`），二进制帧经 `XiaozhiBinaryCodec` 支持 **v1 裸 Opus、v2（16B 大端头含 timestamp，兼容前 8 字节为 0 的网关帧、不死磕头内 version）与 v3（4B 头）**，协商按显式 `hello.version` > `Protocol-Version` 头 > 默认 1；畸形短帧/长度越界宽容忽略不断连。下行默认 24kHz / 60ms Opus 帧按 `pacing-ms` 节流。语音状态机统一在包级 `XiaozhiSession`，由 WS 适配器与 MQTT+UDP 网关共用。
  - xiaozhi MQTT+UDP 桥：`tela.fati.xiaozhi.mqtt.enabled=true`（默认 false，独立于 WS 开关）且四引擎齐备、类路径存在 `tela-fati-mqtt` 与 `tela-fati-local`（`PcmTtsEngine`，经 `name` 字符串条件守卫）时由 `XiaozhiMqttGateway` 启动内嵌 MQTT Broker（3.1.1）与 UDP 通道。官方固件 WS 通道不接受 `transport:"udp"`，UDP 只能在 MQTT+UDP 下用：16B 明文头（首字节 `0x01`、bytes 4..7 `ssrc`）兼作 AES-128-CTR IV，每包独立初始化 Cipher，序列号无符号去重，`nonce` 首字节 `0x01` 且携带 `ssrc` 供服务端路由；未学到设备回程地址前不发 UDP 音频；下行 JSON 直发 PUBLISH 到该设备 MQTT socket 的 `replyTopic`；收到 `goodbye` 关闭会话且**不回发 goodbye**（防乒乓），MQTT TCP 断开同样清理并释放 guard。
  - 引擎会话并发上限：`EngineSessionGuard` 信号量，默认 `tela.fati.max-sessions=1`（Realtime、xiaozhi WS、xiaozhi MQTT+UDP 共享同一个 guard bean）。未知/损坏协议消息宽容忽略、回 Unknown 或 error 事件，不抛异常断连；`response.done` 与 xiaozhi `tts stop` 单次配对严格一次。

## 多供应商 Map 注册表与云端/WebSocket 引擎铁律

- **协议客户端零 SDK 零第三方库**：`local` 中所有云端 LLM/ASR/TTS 客户端只能使用 JDK `java.net.http.HttpClient`（含 `ofInputStream()` SSE）、JDK `java.net.http.WebSocket`（`HttpClient.newWebSocketBuilder()`）与自研 `Json`；禁止引入厂商 SDK（openai-java、dashscope-sdk-java、anthropic-java 等）、`org.java-websocket`、Jackson、OkHttp 或第三方 JSON 库。HTTP/SSE 与 WS 请求/响应字段必须以官方文档核实为准，禁止凭猜测编造字段名。
- **`type` 清单单一事实来源**：支持的协议类型与预设别名集中在 `ProviderEngineFactory` 的 `LLM_ALIASES` / `ASR_ALIASES` / `TTS_ALIASES` 与参数白名单中维护；新增或修改 `type`、参数键、默认值时必须同步 `docs/providers-and-models.md` 与 README 支持矩阵/配置表。
- **Map 键读取统一走 `ProviderSpec`**：禁止在引擎内直接对松散 `Map` 用单种写法的键名取值；统一用 `core.config.ProviderSpec`（已忽略 `-`、`_`、`.` 与大小写）读取。`extra-body` 合并走 `mergeProtected` 保护核心字段（`messages`、`input`、`stream` 等），值为 `null` 表示移除预设默认键。未知键检查只打印键名、绝不打印值。
- **Bean 永不返回 `null`、装配条件用 `Condition`/`Binder`**：starter 引擎 Bean 方法不允许返回 `null` 产生 `NullBean`；是否需要创建 ASR/TTS Bean 由 `ProviderBeanConditions`（Spring `Binder` 读 Environment）决定；`@Bean` 方法签名不得出现 `local` 类型参数（用 `ConfigurableListableBeanFactory` 在方法体内取可选 Bean），`local` 类只在方法体内引用并配 `@ConditionalOnClass(name = ...)`，保证 optional `local` 缺席时类加载安全。
- **密钥脱敏**：异常 message、日志、`formatWsError`/`describeHttpError` 输出中绝不能拼接 `api-key`、`Authorization`、`x-api-key`、`X-Api-Key`、`access-key` 等请求凭据；单测中包含“Key 不出现在异常消息里”的断言，改动相关代码不得删除该断言。
- **JDK WebSocket 使用约束**：`FrameListener` 已统一处理文本分片拼接与每次回调后的 `request(1)`——重写 `Listener` 回调时**必须调用 `webSocket.request(1)`**（否则 JDK 客户端读完首批消息会停住）；同一 `WebSocket` 的回调由 JDK 保证串行执行；主动发送多帧控制消息必须用 `CompletableFuture.thenCompose` 链式串接或从单线程带 `Future.get` 确认发送以保证顺序；`Subscription.cancel()` 必须调用 `ws.abort()` 立即断开。
- **裸 PCM16 流式分块偶数对齐**：任何输出 `outputEncoding()=="pcm16"` 的流式引擎，在下发每个 `byte[]` 前必须用 `StreamingHttpSupport.Pcm16Aligner`（或同等机制）保证偶数字节长度，防止下游 `AudioResampler.process` 因奇数长度抛异常。DashScope TTS 尾帧 `output.audio.url` 一律忽略不下载。
- **文档同步扩展**：改供应商/`type`/参数键/`punctuation` 配置 -> 同步 `docs/providers-and-models.md`、`README.md` 配置表与支持矩阵、`docs/voice-pipeline-and-protocols.md` 引擎表；新增 `docs/*.md` 主题页必须**同时**加入根 `README.md` 与 `docs/README.md` 两张导航表。

## 测试铁律

- **零模型、零外网**即可跑全部 JUnit 测试（模型、麦克风、真实 Ollama / Edge TTS 只允许在 examples 手动演示中使用，不进单测）。
  - LLM HTTP/SSE：用 JDK 内置 `com.sun.net.httpserver.HttpServer` 起本地端口 mock。
  - WebSocket 服务端测试：Spring `WebSocketSession` 用 JDK `Proxy` 实现假会话（`ServerHandlersIntegrationTest` 参考写法）。
  - sherpa 相关本地引擎只在构造真实模型时才加载 native，单测不要实例化需要模型的类（`AutoConfigurationTest` 用 mock bean 验证装配条件）。
- **音频质量断言用 DFT 频谱主峰**（如 440Hz / 1000Hz 正弦经过 MP3 编解码或重采样后主峰仍在预期频率附近），不要用容易因精确零点计数偏差出错的过零率。MP3/Opus 有损编解码用容差断言（SNR/能量/长度范围），不要断言逐字节相等（编解码延迟/ lookahead 存在）。

## 代码风格与文档规范

- 格式化：**Spotless + google-java-format `AOSP` 风格（4 空格缩进）**，`removeUnusedImports`、import 排序、去行尾空白、文件末尾换行。禁止 `import x.*`（静态导入如 `org.junit.jupiter.api.Assertions.*` 允许），禁止 Tab 缩进 Java 文件。
- **禁止内联全路径（FQN）类名**：代码记号区（方法体、字段声明、参数/返回类型、泛型实参）统一用 `import` 后的简单类名，不写 `java.util.Arrays.copyOf(...)`、`io.github...Xxx` 这类内联全限定类名；嵌套类型 import 顶层类后写 `外层.内部`（如 `Flow.Publisher`）。唯一例外是**同名冲突消歧**（如同文件同时引用 `audio.SpeechSegment` 与 `com.k2fsa.sherpa.onnx.SpeechSegment`）：此时只让一方用简单名、另一方保留 FQN——优先让本文件引用频次高的一方用简单名，频次相当时项目自有 SPI/类型优先。注解中的 `@ConditionalOnClass(name = "全限定类名")` 字符串是刻意不触发类加载的写法，不要改成 class 字面量，也不要把它当代码 FQN 改掉。
  - Checkstyle 已启用 `UnnecessaryFullyQualifiedType` + `RegexpSinglelineJava`（id `noInlineFqn`，用 `[^"]*?` 排除字符串字面量、不误伤 `@ConditionalOnClass(name = ...)`）自动拦截内联 FQN，同名冲突消歧文件（`SherpaVadEngine.java`、`SherpaKeywordSpotter.java`）在 `suppressions.xml` 精确豁免。已知局限：正则按行匹配且不跨字符串字面量，同一行先出现字符串字面量再写嵌套 FQN 时可能漏检，需评审兜底。
- Checkstyle 只管语义卫生与命名（不与格式化器重叠缩进/换行规则）：禁止 `printStackTrace()`，禁止库代码 `System.out.println/print`（`LlmDemoRunner` 已在 `suppressions.xml` 精确豁免）；空块必须写注释说明为什么为空；启用 `StringLiteralEquality`（禁字符串字面量 `==`）与 `MissingOverride`（带 `{@inheritDoc}` 的覆写必须加 `@Override`，注意该规则在 Checkstyle 中仅覆盖 `@inheritDoc` 场景）。
- 注释只写 **WHY**（非显然约束、坑、协议出处），公开 SPI 写简短 Javadoc；不要写解释 WHAT 的流水账注释或过期历史引用。
- 提交信息：Conventional Commits + 中文描述，如 `fix(codec): 修复单声道 MP3 编码音调翻倍`（详见 `CONTRIBUTING.md`）。
- **文档同步**：改动 `tela_audio.h` -> 同步 `docs/native-codec-api.md`；改 `TelaFatiProperties` -> 同步 README 配置表；改供应商 `type`/参数键 -> 同步 `docs/providers-and-models.md`；改协议事件/端点 -> 同步 `docs/voice-pipeline-and-protocols.md`；改构建脚本/`deps.env`/加载顺序 -> 同步 `docs/build-and-packaging.md`。提交前跑 `bash scripts/check-docs.sh`（规范详见 `docs/README.md`）。

## 禁止事项

- 禁止引入 `opus-java` / `opus-java-natives` / `jlayer`（本项目的核心目标就是摆脱它们造自己的轮子）。
- 禁止给 `core`/`vad`/`asr`/`llm`/`tts`/`codec`/`local` 或协议 JSON 层引入 Jackson / Gson / Reactor / 第三方 HTTP 客户端。
- 禁止修改全局或仓库 `.git/config`（包括 `git config user.*`、remote 配置）；未经用户明确指令**不 push、不新增 remote、不 force-push、不 reset --hard、不 amend 已存在的提交**。需要一次性指定提交身份时用 `git -c user.name=... -c user.email=... commit`。
- 禁止删除用户磁盘上的 `.idea/`（只需保持它被 `.gitignore` 忽略）。
- 下载外部依赖**禁止关闭 TLS 证书校验（`curl -k`）**，禁止从不明第三方镜像下载 jar/dll。GitHub DNS 异常时只能用 `curl --resolve github.com:443:<官方IP>`（保持证书校验）处理。解压或读取外部下载归档时放在独立临时目录，不要从下载目录内启动解释器或构建工具。
- 供应链：升级第三方 C 依赖版本只改根目录 `deps.env` 并同步更新 `native/cmake/deps.sha256`，禁止绕过 SHA256 校验。
