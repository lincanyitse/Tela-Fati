# 贡献指南（CONTRIBUTING）

感谢参与 Tela Fati 自研版的建设！本项目的核心价值主张是**造自己的轮子**：自研 C wrapper + JNA Direct Mapping 做音频底座，零多余第三方依赖的 Java SPI 做上层抽象。为了保证代码、ABI 与文档长期一致，请遵守以下约定。

## 1. 环境准备

| 依赖 | 版本要求 | 说明 |
| --- | --- | --- |
| JDK | **21+**（本仓库用 `release=21` 编译） | 本机若为 JDK 25，请设置 `JAVA_HOME` 指向 JDK 25 后正常用 `./mvnw` |
| Maven | 3.9.16（推荐直接用 `./mvnw` / `.\mvnw.cmd`） | `only-script` wrapper，无需额外安装 |
| C 构建工具链 | CMake + 编译器（Windows 推荐 [w64devkit](https://github.com/skeeto/w64devkit)，或 MSVC / MinGW；Linux gcc/clang；macOS clang/Xcode CLT） | `scripts/build-native.sh` 在 Windows 会自动探测 `W64DEVKIT_HOME` 或常见安装目录 |
| sherpa-onnx jar | 2.0.3（与根 `pom.xml` 的 `sherpa-onnx.version` 对齐） | 不在 Maven Central，需执行 `bash scripts/install-sherpa-onnx.sh auto` 安装到 `~/.m2` |

首次完整构建（Git Bash / Linux / macOS）：

```bash
bash scripts/build-native.sh
bash scripts/install-sherpa-onnx.sh auto
./mvnw -B clean verify
```

Windows 纯 PowerShell 用户：

```powershell
powershell -ExecutionPolicy Bypass -File scripts/build-native.ps1
powershell -ExecutionPolicy Bypass -File scripts/install-sherpa-onnx.ps1
.\mvnw.cmd -B clean verify
```

## 2. 分支与提交规范

### 分支命名

- 新功能：`feat/<topic>`（如 `feat/aac-wrapper`）
- 缺陷修复：`fix/<topic>`（如 `fix/mp3-mono-stride`）
- 重构 / 性能 / 构建 / 文档：`refactor/<topic>`、`perf/<topic>`、`build/<topic>`、`docs/<topic>`

### Commit Message（Conventional Commits + 中文描述）

格式：

```text
type(scope): 简明中文描述

可选正文：说明为什么改（动机）、改动方案、影响面与验证方式（修复类问题建议写根因，而不只是现象）。
```

- `type` 取值：`feat`、`fix`、`perf`、`refactor`、`test`、`docs`、`style`、`build`、`ci`、`chore`。
- `scope` 取模块或子系统名：`native`、`codec`、`core`、`vad`、`asr`、`llm`、`tts`、`local`、`starter`、`examples`、`build`、`ci`、`docs` 等；跨模块可省略 scope（如 `chore: ...`）。
- 示例：
  - `fix(native): 单声道 MP3 改用 lame_encode_buffer 修复音调翻倍`
  - `feat(codec): 支持 Opus FEC 带内纠错解码接口`
  - `docs(readme): 补充 Realtime 与 Xiaozhi 启动参数说明`

**Git 提交纪律**：不修改全局/仓库 git config；未经维护者明确要求不 push；一个 commit 聚焦一个逻辑变更，不把无关格式化重排混进 bugfix（纯格式化单独用 `style` commit）。

## 3. 代码风格与质量门禁

门禁与 CI 完全一致，绑定在 Maven `verify` 阶段：

- **Spotless（管排版）**：`google-java-format` `AOSP` 风格（4 空格缩进）、移除未使用 import、import 排序、去行尾空格、末尾换行，以及根/子模块 `pom.xml` 的空白与换行检查。`.mvn/jvm.config` 已配置 `jdk.compiler` 模块开放参数，直接跑 `./mvnw` 即可。
- **Checkstyle（管语义卫生与命名，不与格式化重叠）**：禁 Tab、禁行尾空白、禁通配符 import（测试里的 JUnit `Assertions.*` 静态通配允许）、`UnusedImports`、命名规范（`MethodName`/`ParameterName` 等驼峰）、空块需有注释说明、禁 `printStackTrace()`、禁库代码 `System.out`；并包含两条 JDK 语义规则：`StringLiteralEquality`（禁止字符串字面量 `==`/`!=` 比较）与 `MissingOverride`（带 `{@inheritDoc}` Javadoc 的覆写必须加 `@Override`）；以及禁止内联全限定类名（`UnnecessaryFullyQualifiedType` + `noInlineFqn` 正则，同名冲突消歧文件在 `suppressions.xml` 精确豁免；正则不跨字符串字面量匹配，同行字符串字面量之后的嵌套 FQN 属已知漏检盲区，由评审兜底）。
  - 配置文件：`config/checkstyle/checkstyle.xml`。
  - 豁免文件：`config/checkstyle/suppressions.xml`。**豁免必须精确到具体规则与文件**，禁止整模块或宽泛正则放水。现有两处合法豁免：`LlmDemoRunner` 的 `System.out`（控制台逐字打印回复）、`TelaAudioLibrary` 的方法/参数命名（JNA Direct Mapping 必须与 C 符号一致）。

标准工作流：

```bash
./mvnw -B -ntp spotless:apply   # 1. 自动修复排版
./mvnw -B -ntp clean verify     # 2. 跑全部测试 + Spotless/Checkstyle check
bash scripts/check-docs.sh      # 3. 改了文档或公开接口时必跑
```

IDE 提示：IntelliJ IDEA 开启内置 EditorConfig 支持（`.editorconfig` 已提交），建议配置 Save Action 调用 google-java-format（AOSP，4 空格）或直接依赖 `spotless:apply`。

代码风格补充约定（不依赖工具强行拦截的部分）：
- **不内联全限定类名（FQN）**：方法体、字段与参数/返回值类型里用 `import` 后的简单类名（如 `Arrays.copyOf` 而非 `java.util.Arrays.copyOf`，嵌套类 import 外层类后写 `Flow.Publisher`），让 Spotless 自动排序与清理 import。唯一的例外是同名类型冲突（如项目 `SpeechSegment` 与 sherpa `SpeechSegment` 同用）：只让一方用简单名、另一方保留 FQN，优先让本文件引用频次高的一方用简单名。
- `@ConditionalOnClass(name = "io.github...")` 这类字符串属性是有意的类加载隔离手段，保持字符串形式，不要为了消除 FQN 改成 class 字面量。

## 4. 原生 C wrapper 开发规范

1. 只改 `native/` 自有源码与 `native/tests/test_ta.c`；第三方源码由 CMake 下载解压到构建目录，**不要手工改第三方源码**（需要编译宏或编译选项时在 `ThirdParty.cmake` 处理）。
2. 新增导出函数：
   - 在 `native/include/tela_audio.h` 以 `TA_API` 声明，函数名必须以 `ta_` 开头；
   - 在 `native/src/` 实现（保持 `-Wall -Wextra -Werror` / MSVC `/W4 /WX` 零告警）；
   - 在 `TelaAudioLibrary.java` 增加同名方法声明（参数类型用 `Pointer` / `IntByReference` / `byte[]` / `short[]` 与 C 指针对齐）；
   - 若属不兼容 ABI 变更，递增 `TA_ABI_VERSION`（C）与 `TelaAudioLibrary.ABI_VERSION`、`ABI_VERSION_HEX`（Java）；
   - 在 `native/tests/test_ta.c` 添加覆盖正常路径、边界（空指针/0 长度/小缓冲区）的断言。
3. 参数常量优先用 `TA_PARAM_*` 枚举扩展，不要随便魔法数字；Java 侧同步在 `TelaAudioLibrary` 声明常量。
4. 长度单位牢记：PCM 参数是 int16 采样值个数（帧 × 声道），压缩数据参数是字节数。

## 5. 测试要求

- 所有新增功能都要有对应 JUnit 测试（或 C 层功能在 `test_ta.c` 覆盖）；单测**不允许**依赖外网、真实 API Key、本地模型文件、声卡/麦克风。
- HTTP/SSE 用 JDK `HttpServer` 本地模拟；WebSocket 会话用 JDK `Proxy` 模拟 `WebSocketSession`。
- 音频频率/音高正确性用 DFT 频谱主峰验证（不要用过零率这种对零点敏感的指标）。
- PR 合并前 `./mvnw -B clean verify` 在本地或 CI 三平台全绿。

## 6. 文档同步规范（硬性要求）

文档写在 `docs/`（索引与规范见 [docs/README.md](docs/README.md)），文件名一律小写 kebab-case，单 H1，行内链接使用相对路径。

代码与文档同步矩阵（改了左列，必须同步右列）：

| 改动的代码 / 配置 | 必须同步检查的文档 |
| --- | --- |
| `native/include/tela_audio.h`（函数、`TA_PARAM_*`、错误码、`TA_ABI_VERSION`） | [docs/native-codec-api.md](docs/native-codec-api.md)、[docs/codec-and-audio.md](docs/codec-and-audio.md) |
| `NativeAudio.java` 加载顺序、`platformId()`、`tela-fati-codec/pom.xml` native 打包 profile | [docs/build-and-packaging.md](docs/build-and-packaging.md)、[README.md](README.md) |
| `TelaFatiProperties.java` / `*AutoConfiguration.java` 配置项与装配条件 | [README.md](README.md) 配置表、[docs/voice-pipeline-and-protocols.md](docs/voice-pipeline-and-protocols.md) |
| `RealtimeServerProtocol` / `XiaozhiProtocol` / WebSocket Handler 行为 | [docs/voice-pipeline-and-protocols.md](docs/voice-pipeline-and-protocols.md)、[README.md](README.md) |
| `deps.env`、`scripts/build-native.*`、`scripts/install-sherpa-onnx.*` | [docs/build-and-packaging.md](docs/build-and-packaging.md)、[README.md](README.md) |
| 模块划分 / 关键数据流 / 打断状态机 | [docs/architecture.md](docs/architecture.md) |

提交前执行 `bash scripts/check-docs.sh`（CI 也会执行）。

## 7. Pull Request 检查清单

提交 PR 前请确认 [PR 模板](.github/pull_request_template.md) 中的检查项已逐项勾选：
- 已在本地运行 `./mvnw -B -ntp spotless:apply` 和 `./mvnw -B clean verify` 并通过；
- 新增/修改的公开行为有零外网、零模型依赖的单元测试；
- 涉及 C ABI 时已同步 `TelaAudioLibrary.java` 并按需递增 `TA_ABI_VERSION`；
- 涉及公开配置、协议或 native API 时已同步 `README.md` 与 `docs/` 对应页面，`bash scripts/check-docs.sh` 通过；
- 第三方 C 依赖版本如有升级，已同步更新 `deps.env` 与 `native/cmake/deps.sha256`；
- 涉及第三方组件或许可变化时，已更新 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

## 8. 安全问题

请勿在公开 Issue 中披露安全漏洞细节、密钥或可用利用代码，请通过仓库维护者私信渠道反馈。
