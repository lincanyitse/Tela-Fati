# Tela Fati 文档中心

欢迎阅读 Tela Fati 自研版文档。本页同时是 **`docs/` 目录的导航索引**与**文档编写、维护、同步规范**的正式约定，CI 中的 `scripts/check-docs.sh` 会强制执行其中可自动校验的部分。

## 文档导航

| 文档 | 适合读者 | 内容概要 |
| --- | --- | --- |
| [architecture.md](architecture.md) | 架构设计者、贡献者、二次开发者 | 分层架构、12 个 Maven 模块职责与依赖边界、C wrapper 分层与符号隐藏、响应式数据流与打断状态机、关键设计取舍 |
| [native-codec-api.md](native-codec-api.md) | C 开发者、绑定维护者、排查 native 问题的人 | `tela_audio.h` 完整参考：31 个导出函数签名与语义、全部 `TA_PARAM_*` 参数表、错误码、句柄状态机、PCM 计数约定、ABI 版本与新增 codec 指南 |
| [codec-and-audio.md](codec-and-audio.md) | 使用音频编解码 / 重采样 / 降噪功能的 Java 开发者 | Java `codec` 包使用指南：Opus、MP3、Speex、Ogg 封装解封装、重采样器、PCM 预处理、WAV、性能与线程安全、常见坑 |
| [voice-pipeline-and-protocols.md](voice-pipeline-and-protocols.md) | 接入或扩展语音助手、对接实时协议的人 | SPI 契约、分句合成、`VoicePipeline` 全双工 barge-in 代际机制、`WakeWordGate`、会话并发控制、OpenAI Realtime（含手动 commit/response.create/工具事件）与 xiaozhi-esp32（v1/v2/v3）协议字段与事件映射 |
| [mqtt-and-xiaozhi-transports.md](mqtt-and-xiaozhi-transports.md) | 接入内嵌 MQTT Broker/Client 或使用 xiaozhi MQTT+UDP 传输的人 | `tela-fati-mqtt` 纯 JDK MQTT 3.1.1 编解码、Broker 与 Client 用法、MQTT+UDP（AES-128-CTR）桥配置、UDP 16B 头格式、ESP32 NVS 与外部 OTA 参数对接 |
| [providers-and-models.md](providers-and-models.md) | 配置云端/WS 模型供应商的使用者、扩展供应商的贡献者 | LLM/ASR/TTS/Embedding 全部 `type` 与预设别名、Qwen/CosyVoice/Paraformer WebSocket 实时协议、阿里云/火山 HTTP SSE、Claude 原生、`tela.fati.providers` Map 注册表、标点恢复与完整 YAML 模板 |
| [rag-and-embeddings.md](rag-and-embeddings.md) | 构建 RAG / 知识库检索的开发者、接入 Embedding 与向量库的人 | `tela-fati-rag` 的 SPI 与纯 Java 实现（切块/关键词/内存向量/混合重排）、`OpenAiEmbeddingEngine`/`OllamaEmbeddingEngine`、`ProviderEngineFactory.createEmbedding` 预设、外部向量库与厂商托管知识库接入 |
| [build-and-packaging.md](build-and-packaging.md) | 构建维护者、发布与部署人员 | 工具链要求、`deps.env` 与 SHA256 供应链校验、第三方依赖升级步骤、CMake 选项与编译坑、`NativeAudio` 五步加载顺序、JAR native 打包与多平台分发 |

其他仓库级入口（位于项目根目录）：

- [项目 README（特性、快速开始、配置表）](../README.md)
- [贡献指南与提交规范](../CONTRIBUTING.md)
- [Claude Code / AI 协作手册与铁律](../CLAUDE.md)
- [更新日志](../CHANGELOG.md)
- [第三方组件与许可证](../THIRD_PARTY_NOTICES.md)

---

## 文档编写规范

### 1. 目录结构与文件命名

- 所有面向使用者和贡献者的长篇技术文档统一放在 `docs/` 目录下，不要在各 Maven 模块目录散落孤立的说明文档；模块特有小段说明应放在模块 `package-info.java` 或并入 `docs/` 对应主题页后用相对路径互链。
- `docs/` 下文件名规则：
  - 首页索引固定为 `docs/README.md`（GitHub 打开 `docs/` 文件夹时会自动渲染它）；
  - 其余文件必须使用**小写英文 kebab-case**：正则 `^[a-z0-9]+(-[a-z0-9]+)*\.md$`，只允许小写字母、数字和单个连字符分隔。
  - 正确：`voice-pipeline-and-protocols.md`、`native-codec-api.md`；
  - 错误：`Native_API.md`（下划线+大写）、`语音协议.md`（中文文件名）、`voicePipeline.md`（驼峰）、`voice--pipeline.md`（双连字符）。
- 新增主题页后**必须同步在 `docs/README.md` 上方的文档导航表与 [README.md](../README.md) 的文档导航表中添加链接**，否则视为文档未接通入口。

### 2. 排版与结构规范

- **编码与换行**：UTF-8 无 BOM、LF 换行、文件末尾保留一个换行符、无行尾空格（Markdown 有意硬换行的行尾双空格除外）。
- **标题层级**：
  - 每篇文档**恰好一个一级标题 `#`**，格式为 `# 中文标题（可选英文主题）`，与文档主题直接对应；
  - 正文从二级标题 `##` 开始递进，不跳级（不出现 `##` 下直接 `####`）；标题不要写花哨编号如 `## 1.2.3`，靠结构本身表达层次（小型参数参考表除外）。
- **目录（TOC）**：篇幅超过约 5 个二级章节的长文在导语后提供目录链接（如 `architecture.md`）；锚点链接由 GitHub 标题规则自动生成，避免在标题里混用括号紧贴数字导致锚点难写（脚本不校验 `#` 片段存在性，需人工确认锚点拼写）。
- **表格与代码块**：
  - 参数、配置项、事件映射优先使用 GFM 表格，表头列明确（如 `属性 | 类型 | 默认值 | 说明`）；
  - **所有代码围栏必须标注语言标签**（```bash、```powershell、```java、```xml、```c、```json、```yaml、```text、```mermaid），禁止裸写 ` ``` ` 代码块；
  - 行内代码（参数名、类名、路径、命令）用反引号 `` ` `` 包裹。
- **图示**：优先使用 GitHub 原生支持的 **Mermaid** 代码块或纯文本 ASCII 图（放在 `text` 代码块中），避免提交二进制截图或无法维护的外部流程图图片。时序图用 `sequenceDiagram`，架构与状态机用 `flowchart` 或 `stateDiagram-v2`。
- **链接**：使用行内相对路径链接 `[描述](relative/path.md)`，不使用底部引用式链接 `[id]: ...`（便于脚本静态检查，减少死链漏检）。外部链接写完整 `https://` URL。链接文字要有意义，不写光秃秃的“点这里”。
- **中文技术写作风格**：简洁准确、主动语态；代码注释和文档只解释 **WHY**（为什么这样设计、上游/协议的约束、踩过的坑），不写显而易见的复述。涉及数字、默认值、采样率、端口、路径时必须**与源码实测一致**，不允许写“一般为”“应该是”凑数。

### 3. 命令与平台可执行性规范

文档中的命令必须能直接复制执行，并明确区分 Shell 环境：

- **Git Bash / Linux / macOS** 共用 `bash` 代码块：路径用正斜杠 `/`，`./mvnw`，环境变量 `export JAVA_HOME=...`。
- **Windows 原生 PowerShell** 用 `powershell` 代码块：路径可用反斜杠或正斜杠，Maven 写 `.\mvnw.cmd`，环境变量写 `$env:JAVA_HOME = "..."`。
- 涉及本机特定安装位置（如 `C:\Users\<name>\Softwares\...`）只能作为“本机示例”标注给出，同时提供通用替代方式（环境变量 `JAVA_HOME`、`W64DEVKIT_HOME` 或把工具加入 `PATH`），禁止把个人机器绝对路径硬编码进仓库脚本默认逻辑。
- 不要把需要访问外网或本地 AI 模型才能成功的命令写成“零依赖一键验证”；标明哪些步骤需要外网下载、哪些需要本地模型或 Ollama 服务。

---

## 文档与代码同步规范

### 1. 单一事实来源（Single Source of Truth）原则

- **版本号**：C 依赖版本以根目录 `deps.env` 为准，Maven 插件/依赖版本以根 `pom.xml` 的 `<properties>` 为准；文档引用版本时与它们核对，不要另造第二处版本常量。
- **C ABI**：`native/include/tela_audio.h` 是 C 接口唯一契约，`TelaAudioLibrary.java` 是其 JNA 镜像。文档中的参数 ID、错误码数值、默认值必须与头文件和 `ta_api.c` 初始化逻辑一致。
- **配置默认值**：`tela.fati.*` 属性说明以 `TelaFatiProperties.java` 字段初始值和各 `*AutoConfiguration` 条件注解为准。

### 2. 代码—文档同步矩阵（强制）

修改左列代码或配置时，必须在**同一个提交/PR 内**同步检查并更新右列文档：

| 改动的代码 / 文件 | 必须同步检查的文档与章节 |
| --- | --- |
| `native/include/tela_audio.h` 新增/修改 `ta_*` 函数、`TA_PARAM_*`、错误码 | [native-codec-api.md](native-codec-api.md) 对应表格与说明；若改变 Java 包装行为同时更新 [codec-and-audio.md](codec-and-audio.md) |
| `TA_ABI_VERSION` / `TelaAudioLibrary.ABI_VERSION` 递增 | [native-codec-api.md](native-codec-api.md) ABI 章节、[build-and-packaging.md](build-and-packaging.md) 缓存目录说明、[../CHANGELOG.md](../CHANGELOG.md) |
| `NativeAudio.java` 加载顺序、`platformId()`、`libraryFileName()` | [build-and-packaging.md](build-and-packaging.md) Native 加载与平台命名章节、[../README.md](../README.md) 排障章节 |
| `tela-fati-codec/pom.xml` native 打包 profile（含 `-Pnative-classifiers`）、`-Pbuild-native`、`-Pall-natives` | [build-and-packaging.md](build-and-packaging.md)、[../README.md](../README.md) |
| `deps.env` 版本/URL、`native/cmake/deps.sha256`、CMake 选项（`TA_WITH_*`） | [build-and-packaging.md](build-and-packaging.md)、[../THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md)（若增减组件或许可证边界变化） |
| `scripts/build-native.*`、`scripts/install-sherpa-onnx.*` 参数或环境变量 | [build-and-packaging.md](build-and-packaging.md)、[../README.md](../README.md) 快速开始与构建章节 |
| `TelaFatiProperties.java` 字段、`TelaFatiAutoConfiguration` / `RealtimeAutoConfiguration` / `XiaozhiAutoConfiguration` / `XiaozhiMqttAutoConfiguration` 装配条件 | [../README.md](../README.md) `tela.fati.*` 配置表、[voice-pipeline-and-protocols.md](voice-pipeline-and-protocols.md)（MQTT 桥另见 [mqtt-and-xiaozhi-transports.md](mqtt-and-xiaozhi-transports.md)） |
| `ProviderEngineFactory` 支持的 `type`/预设别名、参数键、云端/WS 引擎协议字段、`ProviderSpec` 归一化规则 | [providers-and-models.md](providers-and-models.md)、[rag-and-embeddings.md](rag-and-embeddings.md)、[../README.md](../README.md) 支持矩阵与配置表 |
| `tela-fati-rag` 的 SPI/实现与 Embedding 预设 | [rag-and-embeddings.md](rag-and-embeddings.md)、[providers-and-models.md](providers-and-models.md) Embedding 章节、[architecture.md](architecture.md) 模块表 |
| `VoicePipeline` 回调顺序、打断语义、`WakeWordGate` 行为、`SentenceSplitter` 分句规则 | [voice-pipeline-and-protocols.md](voice-pipeline-and-protocols.md)、[architecture.md](architecture.md) |
| `RealtimeServerProtocol` / `RealtimeWebSocketHandler`、`XiaozhiProtocol` / `XiaozhiSession` / `XiaozhiBinaryCodec` / `XiaozhiWebSocketHandler` / `XiaozhiMqttGateway` 事件类型、二进制头或 JSON 字段、路径或音频参数 | [voice-pipeline-and-protocols.md](voice-pipeline-and-protocols.md)、[mqtt-and-xiaozhi-transports.md](mqtt-and-xiaozhi-transports.md)、[../README.md](../README.md) 对应协议章节 |
| 模块增删或模块依赖调整（含新增零依赖 `tela-fati-mqtt`） | [architecture.md](architecture.md) 模块表与依赖图、[../README.md](../README.md)、根 `pom.xml` `<modules>`、`tela-fati-bom/pom.xml` |
| 新增或修改演示 `--tela.fati.demo.*` 参数、模型目录约定 | [../README.md](../README.md) 示例程序与模型目录章节 |

### 3. 自动化门禁与人工复核分工

`scripts/check-docs.sh`（在本地和 CI `build.yml` 中均运行，也可通过 `make docs-check` 调用）自动检查：

1. `docs/*.md` 文件名符合小写 kebab-case 或为 `README.md`；
2. 每个受检 Markdown 文件**恰好一个一级标题 `#`**；
3. 所有**行内相对链接与图片路径**（排除代码块、行内代码、`http(s)://`、`mailto:` 与纯 `#` 锚点链接）解析后指向真实存在的文件或目录（支持带 `#锚点` 的跨文件链接，按去掉片段后的文件路径检查存在性）；
4. 文件为 LF 换行（无 `\r`）且末尾有换行符。

**脚本不替代人工复核的内容**：`#锚点` 拼写是否正确、外部 URL 是否仍可访问、描述是否与技术实现一致、同步矩阵中的相关章节是否漏改。评审 PR 时需对照同步矩阵人工确认。
