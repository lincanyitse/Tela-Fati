# 构建、打包与 Native 加载

本文说明从干净机器构建自研 C wrapper（`tela_audio`）、安装 sherpa-onnx Java 依赖、打包带 native 的 Maven JAR 的完整流程，以及 `NativeAudio` 在运行时的查找顺序与多平台分发方案。

## 目录

- [工具链要求](#工具链要求)
- [供应链版本与 SHA256 校验](#供应链版本与-sha256-校验)
- [构建原生 C wrapper](#构建原生-c-wrapper)
- [安装 sherpa-onnx 依赖](#安装-sherpa-onnx-依赖)
- [Maven 构建与质量门禁](#maven-构建与质量门禁)
- [JAR 内嵌 Native 打包机制](#jar-内嵌-native-打包机制)
- [NativeAudio 五步加载顺序](#nativeaudio-五步加载顺序)
- [平台标识与多平台分发策略](#平台标识与多平台分发策略)
- [通过 Tag 自动发布 Releases](#通过-tag-自动发布-releases)
- [构建常见问题排查](#构建常见问题排查)

---

## 工具链要求

| 工具 | 最低/推荐版本 | 用途 | 本机参考路径（Windows） |
| --- | --- | --- | --- |
| JDK | **21+**（编译目标固定为 `release 21`；用 JDK 25 编译也完全可行） | 编译与运行所有 Java 模块 | `C:\tools\jdk-25`（以 `JAVA_HOME` 指定） |
| Maven | 3.9.16（推荐直接用仓库 `./mvnw` / `.\mvnw.cmd`） | Maven 构建 | `only-script` wrapper 自动下载 Maven 3.9.16（`.mvn/wrapper/maven-wrapper.properties`） |
| CMake | 3.24+（实测兼容 **CMake 4.5.x**） | 配置并编译 C wrapper 与内嵌第三方静态库 | w64devkit 自带 `cmake.exe` |
| C 编译器与构建器 | Windows：**w64devkit**（MinGW-w64 gcc + ninja/make）或 Visual Studio MSVC；Linux：gcc / clang；macOS：Apple Clang（Xcode Command Line Tools） | 编译 `tela_audio.dll` / `libtela_audio.so` / `libtela_audio.dylib` | `C:\tools\w64devkit`（gcc 16.2 + cmake 4.5.1 + ninja） |
| 网络访问 | 首次构建需访问 `downloads.xiph.org`、`downloads.sourceforge.net`、`codeload.github.com` / `github.com`（sherpa jar） | 下载第三方 C 源码归档和 sherpa-onnx jar | 下载后缓存于用户目录，后续构建离线可重复 |

为什么**不需要** MSYS2 的 `autotools` / `libtool` / `perl`？因为 Speex、SpeexDSP 和 LAME 均通过 `native/cmake/ThirdParty.cmake` 中手写的 CMake `STATIC` 目标直接编译源码（精确对照各自 `Makefile`/`lib*.la` 源文件列表和预配置 `config.h`），只有 Opus 与 libsoxr 本身原生使用 CMake（经 `add_subdirectory` 引入）。整条链路只需要 CMake + 一个 C 编译器。

---

## 供应链版本与 SHA256 校验

### 版本唯一数据源：`deps.env`

根目录 `deps.env` 采用与 `audio-codec-api` 一致的 `KEY := VALUE` 格式：

```dotenv
OPUS_VER := 1.5.2
SPEEX_VER := 1.2.1
SPEEXDSP_VER := 1.2.1
SOXR_VER := 0.1.3
LAME_VER := 3.100
# 同时包含对应的 OPUS_URL / SPEEX_URL 等下载地址说明
```

`native/CMakeLists.txt` 用 `file(STRINGS ... REGEX "^[A-Z0-9_]+ *[:]?=.*")` 解析此文件，把 `OPUS_VER` 等变量赋给 CMake 作用域并传给 `ThirdParty.cmake` 拼接下载 URL（CMakeLists 内**不再硬编码任何依赖版本号**）。若缺少必需 key，CMake 配置阶段直接 `FATAL_ERROR`。

### 强制 SHA256 白名单：`native/cmake/deps.sha256`

格式为每行一条 `文件名=64位十六进制SHA256`（`#` 开头为注释行），例如：

```text
opus-1.5.2.tar.gz=65c1d2f78b9f2fb20082c38cbe47c951ad5839345876e46941612ee87f9a7ce1
speex-1.2.1.tar.gz=4b44d4f2b38a370a2d98a78329fefc56a0cf93d1c1be70029217baae6628feea
...
```

`ThirdParty.cmake` 中的 `ta_fetch_archive(name filename ... urls)` 执行规则：

1. 通过 `ta_lookup_sha256` 查找期望哈希——支持 CMake 显式传参覆盖（如 `-DTA_OPUS_SHA256=<64hex>`），否则读取 `deps.sha256`（路径可通过缓存变量 `TA_DEPS_SHA256_FILE` 指定，默认 `native/cmake/deps.sha256`）。若找不到 64 位合法哈希，**直接配置失败**，不会静默跳过校验。
2. 缓存文件位置：`TA_DEPS_CACHE_DIR`（CMake `CACHE PATH`），未指定时默认 `${USERPROFILE}/.cache/tela-audio-deps`（Windows）或 `${HOME}/.cache/tela-audio-deps`（Linux/macOS）；`scripts/build-native.sh` 支持同名环境变量 `TA_DEPS_CACHE_DIR` 透传。
3. 命中本地缓存且文件大小 `> 10000` 字节时，先算 SHA256 与期望值比对：**不匹配直接报错终止**（不会删除你的缓存文件偷偷重下掩盖问题，而是提示“请删除损坏缓存后重试”）。
4. 需要下载时：按顺序尝试官方 URL 与备用官方镜像 URL（`file(DOWNLOAD ... TLS_VERIFY ON TIMEOUT 300 INACTIVITY_TIMEOUT 30)`，**强制 TLS 证书校验**），写入 `.part` 临时文件；下载成功且大小合规后计算 SHA256：
   - 与清单一致才 `file(RENAME)` 原子重命名为正式缓存文件并采用；
   - 某个镜像哈希不匹配或下载失败只记 `WARNING`、删除 `.part` 并尝试下一个镜像；
   - 所有镜像都失败则 `FATAL_ERROR` 终止配置。
5. 解压使用 CMake 内置 `cmake -E tar xf`（无需系统 tar/unzip），写入构建目录 `native/build/_deps/src/<name>/` 并打 `.extract-stamp` 与 `.src-dir` 标记避免重复解压。

### 升级第三方依赖版本的标准流程

1. 修改根目录 `deps.env` 中对应的 `<NAME>_VER`（如 `OPUS_VER := 1.5.3`）与 URL（若上游 URL 结构变了）。
2. 下载对应版本官方源码压缩包（注意 soxr 清单中文件名形如 `soxr-0.1.3.tar.gz`、LAME 为 `lame-3.100.tar.gz`，以 `ThirdParty.cmake` 传入 `ta_fetch_archive` 的 `filename` 为准），从官方发布页核对官方公布 SHA256，并在本地计算下载文件哈希复核一致：
   ```bash
   sha256sum ~/.cache/tela-audio-deps/opus-1.5.3.tar.gz
   ```
3. 更新 `native/cmake/deps.sha256` 中对应行（旧版本行可删可留作注释，但当前文件名行必须匹配）。
4. 清理旧的解压/构建缓存后重跑原生构建和测试（确认源码列表、`config.h` 宏、API 兼容性在新版本中未变）：
   ```bash
   rm -rf native/build
   bash scripts/build-native.sh
   ```
5. 在 `THIRD_PARTY_NOTICES.md` 版本表（如写了具体版本）与 [CHANGELOG.md](../CHANGELOG.md) 中同步记录升级。

---

## 构建原生 C wrapper

### Windows + w64devkit（推荐，免 Visual Studio）

脚本会自己找编译器：`scripts/build-native.sh` 和 `scripts/build-native.ps1` 在 `cmake` 或 `gcc` 不在 `PATH` 时，按以下顺序寻找 w64devkit：
1. 环境变量 `W64DEVKIT_HOME`；
2. `%USERPROFILE%\Softwares\w64devkit`；
3. `/c/Users/<username>/Softwares/w64devkit`、`/d/Softwares/w64devkit`、`/c/w64devkit`（bash 版候选）。

也可以手动把 w64devkit 的 `bin` 目录加到 `PATH`。

**Git Bash**（同时适用于 Linux/macOS）：

```bash
# 可选：指定并行度或缓存目录
export JOBS=8
bash scripts/build-native.sh
```

**Windows PowerShell**（无需 Git Bash）：

```powershell
powershell -ExecutionPolicy Bypass -File scripts/build-native.ps1
# 可选参数：-BuildDir <路径> -Generator <CMake生成器名> -Jobs <并行数>
# MSVC 示例（需系统已装 Visual Studio C++ 工作负载和 CMake；显式传 -Generator 时走 VS 生成器）：
# .\scripts\build-native.ps1 -Generator "Visual Studio 17 2022"
```

脚本行为细节：
- Windows 下优先用 `Ninja` 生成器（检测到 `ninja` 与 `gcc`），否则 `Unix Makefiles`（检测到 `gcc` 与 `make`）；使用 MinGW gcc 时传 `-DCMAKE_C_COMPILER_WORKS=TRUE -DCMAKE_C_COMPILER_ID=GNU` 绕过 CMake 对 MinGW CompilerId 测试程序需要预装 DLL 的误判；同时传 `-DCMAKE_BUILD_TYPE=Release -Wno-deprecated -Wno-policy`。
- 若用 MSVC 多配置生成器（产物落在 `native/build/Release/`），脚本会自动把 `tela_audio.dll` 和 `test_ta.exe` 复制一份到 `native/build/` 根目录，保证 JAR 打包和开发态加载路径统一。
- 编译完成后**自动运行 `test_ta` 原生测试**（Windows 下先把 `native/build` 加进进程 `PATH` 确保 `test_ta.exe` 找得到 `tela_audio.dll`）。测试不通过则脚本非 0 退出，不会产出“测试失败但构建成功”的假状态。

### 手动 CMake 与可选编译开关

CMake 选项（默认值都在 `native/CMakeLists.txt` 中用 `option(...)` 声明）：

| 选项 | 默认 | 关闭效果 |
| --- | --- | --- |
| `TA_WITH_OPUS` | `ON` | 关闭后不链接 libopus；`ta_opus.c` 仍参与编译，创建 Opus 句柄会失败。当前版本请保持默认 `ON` |
| `TA_WITH_SPEEX` | `ON` | 同时关闭 Speex 编解码与 **SpeexDSP**（重采样器 SpeexDSP 后端与 `PcmPreprocessor` 预处理依赖 SpeexDSP！关闭后 `TA_RESAMPLE_AUTO` 只能用 soxr，预处理不可用） |
| `TA_WITH_SOXR` | `ON` | 关闭 libsoxr 重采样后端（LGPL 组件），`TA_RESAMPLE_AUTO` 自动回退到 SpeexDSP 重采样 |
| `TA_WITH_LAME` | `ON` | 关闭 libmp3lame MP3 编码（LGPL 组件）；**MP3 解码（minimp3，CC0）依然保留可用** |
| `TA_BUILD_TESTS` | `ON` | 不构建 `test_ta` 测试程序（交叉编译时可关） |
| `TA_DEPS_CACHE_DIR` | 见上文 | 第三方归档缓存目录路径 |
| `TA_DEPS_ENV_FILE` | `../deps.env`（相对 `native/`） | 自定义依赖版本文件位置 |

手动构建命令（无 wrapper 脚本环境）：

```bash
cmake -S native -B native/build -DCMAKE_BUILD_TYPE=Release -Wno-deprecated -Wno-policy
cmake --build native/build --config Release --parallel 8
cd native/build && ctest --output-on-failure   # 或直接 ./test_ta
```

### 自有代码严格告警与零告警原则

`tela_audio` 目标自身源码开启严格告警（第三方静态库目标保持各自宽松设置，不改第三方代码）：
- GCC / Clang / MinGW：`-Wall -Wextra -Werror -Wno-unused-parameter`（同时 `-fvisibility=hidden`）；
- MSVC：`/W4 /WX /wd4127`（`/wd4127` 屏蔽条件表达式常量导致的常规宏分支提示）。

所有平台告警都必须清零，不允许通过给 `tela_audio` 加 `-Wno-error` 绕过。

---

## 安装 sherpa-onnx 依赖

sherpa-onnx 的 Java 绑定 jar（`sherpa-onnx-jvm`）与平台 native jar（`sherpa-onnx-native-lib-*`）**不发布在 Maven Central**，因此直接 `./mvnw verify` 前需要先把它们放进本地 Maven 仓库 `~/.m2/repository`。

```bash
# Git Bash / Linux / macOS（推荐方式）
bash scripts/install-sherpa-onnx.sh auto
# 可选参数：
#   auto          根据当前 OS/CPU 自动判断（win-x64 / linux-x64 / osx-aarch64 等）
#   all           安装全部 6 个平台 native jar + jvm jar（打全平台 fat jar 时用）
#   win-x64 | win-arm64 | linux-x64 | linux-aarch64 | osx-x64 | osx-aarch64
```

可选环境变量：
- `SHERPA_ONNX_VERSION`：默认 `2.0.3`（必须与根 `pom.xml` 中 `<sherpa-onnx.version>` 一致）；
- `MAVEN_REPO_LOCAL`：自定义本地 Maven 仓库路径（默认 `~/.m2/repository`，Git Bash 下会优先解析 Windows `USERPROFILE` 对应的 `.m2/repository`，避免写到 MSYS 虚拟 home 导致 Maven 找不到）；
- `TA_SHERPA_CACHE_DIR`：sherpa 下载 zip/jar 缓存目录（默认 `~/.cache/tela-audio-deps/sherpa`）。

脚本做了什么（以及为什么不用 `mvn install:install-file`）：
1. 从 `https://github.com/k2-fsa/sherpa-onnx/releases/download/v<VERSION>/` 下载 `sherpa-onnx-jvm-<VERSION>.jar` 和对应平台的 `sherpa-onnx-native-lib-<platform>-<VERSION>.jar`。
2. **网络容错与 TLS 安全**：先直接 `curl -fSL` 下载并检查文件头两个字母是否为 `PK`（ZIP/JAR 魔数，防止下载到 GitHub 的 HTML 错误页）；直连失败时，自动用官方公布的 GitHub IP 列表配合 `curl --resolve github.com:443:<ip>` 重试——**保留了 TLS 证书域名校验**，不使用 `-k` 关闭验证。脚本优先调用 `/c/WINDOWS/System32/curl.exe`（Windows 系统自带 curl，避开某些 Git 发行版自带的调试版 curl）。
3. 直接往本地仓库目录写入 `<artifact>-<VERSION>.jar` 与同坐标最小 `<artifact>-<VERSION>.pom`（纯 shell 写文件，不调用 `mvn`，因此不要求 `mvn` 在 PATH 上，也不会额外触发 Maven 插件下载）。

Windows PowerShell 用户也有对应的 `scripts/install-sherpa-onnx.ps1`，参数为 `-Version "2.0.3"`（默认与 bash 版一致）、`-Platform "auto"`（可选 `auto`/`all`/6 个平台标识，默认自动按当前机器判断）、`-MavenRepoLocal ""`（留空时读环境变量 `MAVEN_REPO_LOCAL`，否则用 `%USERPROFILE%\.m2\repository`），直接不带参数运行 `.\scripts\install-sherpa-onnx.ps1` 即可。

---

## Maven 构建与质量门禁

设置好 `JAVA_HOME`（指向 JDK 21 或更高）并完成前两步（native 构建 + sherpa 安装）后：

```bash
# 快速跑测试（不跑 verify 门禁）
./mvnw -B test

# 完整门禁验证（与 CI 完全一致）：编译 release 21 + 全部 JUnit + Spotless check + Checkstyle check + repackage
./mvnw -B clean verify

# 安装到本地仓库供其他项目引用
./mvnw -B clean install

# 改完代码自动格式化
./mvnw -B -ntp spotless:apply
```

门禁配置要点：
- 根 `pom.xml` 的 `<pluginManagement>` 锁定插件精确版本：`spotless-maven-plugin:3.12.0`（内置 `google-java-format:2.0.0`，`style('AOSP')` 4 空格）、`maven-checkstyle-plugin:3.6.0`（显式指定核心 `checkstyle:14.5.0` 插件依赖）。
- `<build><plugins>` 将二者绑定到 `verify` 阶段执行 `<goal>check</goal>`。日常 `mvn test` 不触发它们，保证反馈快；CI 跑 `./mvnw -B -ntp clean verify` 强制卡口。
- `.mvn/jvm.config` 为 Maven JVM 配置了 google-java-format 2.0 访问 javac 内部 API 所需的全部 `--add-exports` / `--add-opens` 参数以及 `--enable-native-access=ALL-UNNAMED`，Windows/Linux/macOS 执行 `./mvnw` 时自动生效（注意：如果你绕过 wrapper 直接调用外部 IDE 内嵌 Maven 的 Runner，请确认 IDE 也读取了 `.mvn/jvm.config`）。
- **JDK 23+ / JDK 25 注解处理器陷阱**：从 JDK 23 起，javac 默认不再自动执行 classpath 上的注解处理器。因此 `tela-fati-spring-boot-starter/pom.xml` 显式在 `maven-compiler-plugin` 的 `<annotationProcessorPaths>` 中声明了 `spring-boot-configuration-processor`（版本取 `${spring-boot.version}`），保证 `TelaFatiProperties` 字段上的中文 Javadoc 能生成 `META-INF/spring-configuration-metadata.json` 供 IDE 自动补全。单元测试 `ConfigurationMetadataTest` 与 `./mvnw clean verify` 已强制校验其生成与中文描述。
- Surefire 插件 `<argLine>@{argLine} --enable-native-access=ALL-UNNAMED</argLine>`（配合 `<argLine></argLine>` 空默认属性防止未引用属性报错），保证 fork 出的测试 JVM 允许 JNA 本地访问且兼容 JaCoCo 等 agent 的 `@{argLine}` 占位符写法。
- **原生库存在与否与 Java 单测的关系**：`tela-fati-codec` 与 `tela-fati-local`/`examples` 中用到 native 编解码的测试会在测试期间加载 `tela_audio`。在本仓库工作区运行时，`NativeAudio` 会自动向上找到 `native/build/`；如果机器上没有编出 `tela_audio` 就跑 `mvn test`，涉及 native 的测试会因 `UnsatisfiedLinkError` 失败。CI 是**先跑 `scripts/build-native.sh` 再跑 `./mvnw clean verify`**，顺序不能反。

---

## JAR 内嵌 Native 打包机制

`tela-fati-codec/pom.xml` 通过 Maven `<resources>` 把 `native/build/` 根目录下的动态库直接打进 `tela-fati-codec-1.0.0-rc1.jar`：

```xml
<resource>
    <directory>${project.basedir}/../native/build</directory>
    <targetPath>native/${native.platform.dir}</targetPath>
    <filtering>false</filtering>
    <includes>
        <include>tela_audio.dll</include>
        <include>libtela_audio.so</include>
        <include>libtela_audio.dylib</include>
    </includes>
</resource>
```

- `${native.platform.dir}` 由 6 个按 `<os><family>/<arch>` 自动激活的 Maven profile 注入（`native-win-x64`、`native-win-arm64`、`native-linux-x64`、`native-linux-arm64`、`native-osx-x64`、`native-osx-arm64`），值与 `NativeAudio.platformId()` 完全一致。
- `<failOnError>false</failOnError>` 的作用：如果当前机器还没运行 `scripts/build-native`（例如只改纯 Java SPI 模块代码的 CI job），资源插件不会因为找不到 `tela_audio.dll` 报错中断整个 Maven 构建。但代价是**如果你忘了先编 native 就 `mvn package`，打出的 jar 里会缺少 `/native/...` 文件**——分发前请务必检查 `jar tf tela-fati-codec-*.jar | grep native`。
- 只想编 native 不碰 Maven 配置时：先跑 `scripts/build-native.sh` 再跑 `./mvnw package` 即可。
- `-Pbuild-native` profile：`tela-fati-codec/pom.xml` 提供 `build-native` profile，在 `generate-resources` 阶段通过 `exec-maven-plugin` 执行 `bash scripts/build-native.sh`（工作目录为仓库根）。适合 Linux/macOS/Windows Git Bash 下用单条命令 `./mvnw -Pbuild-native -pl tela-fati-codec -am clean package` 一步完成原生库+Java jar 构建（前提是 `bash` 可用，纯 Windows cmd/PowerShell 用户建议分两步用 `.ps1`）。

---

## NativeAudio 五步加载顺序

`NativeAudio.ensureLoaded()` 是 `synchronized` 懒加载（首次成功后置 `loaded=true` 立即返回，失败会记录 `lastFailure` 并抛带详细提示的 `UnsatisfiedLinkError`）。内部 `resolveLibrary()` 按以下顺序**命中即止**：

```mermaid
flowchart TD
    A["开始 ensureLoaded()"] --> B{"1. JVM 属性 tela.audio.native.path<br/>非空?"}
    B -- "是" --> B1["若指向目录则拼接库文件名<br/>文件存在则 NativeLibrary.getInstance(absPath) 加载<br/>文件不存在直接抛 UnsatisfiedLinkError（不继续回退）"]
    B -- "否" --> C{"2. JVM 属性 tela.audio.native.dev.dir<br/>指定构建目录?"}
    C -- "是且文件存在" --> L["loadByPath 加载"]
    C -- "否 / 未找到" --> D{"3. 从 user.dir 向上最多 5 级<br/>找 native/build/[Release/]库文件?"}
    D -- "找到" --> L
    D -- "未找到" --> E{"4. JAR 资源存在<br/>/native/<platformId>/<libFile>?"}
    E -- "存在" --> E1["释放到临时目录后原子 move 落盘<br/>再 loadByPath 加载"]
    E -- "不存在" --> F["5. System.loadLibrary(\"tela_audio\")<br/>从 java.library.path 加载"]
    B1 --> R["Native.register(TelaAudioLibrary.class, lib)<br/>校验 ta_abi_version == ABI_VERSION"]
    L --> R
    E1 --> R
    F --> R
```

五步详细规则：

1. **显式指定路径** `-Dtela.audio.native.path=<文件或目录>`：
   - 值可以是动态库文件的完整路径，也可以是**所在目录**（传目录时自动拼接 `tela_audio.dll` / `libtela_audio.so` / `libtela_audio.dylib`）。
   - 若该路径最终不存在对应文件，**立即抛异常报错**，不会悄悄回退去加载别的版本——这样上线环境配错路径能第一时间暴露。
2. **开发目录提示** `-Dtela.audio.native.dev.dir=<目录>`：在该目录及 `Release/` 子目录下寻找当前平台库文件；找到即加载，找不到继续下一步。
3. **工作区自动发现**：从当前工作目录 `user.dir` 开始逐级向父目录查找（最多 5 层），查找 `<cwd>/native/build/<libFile>` 和 `<cwd>/native/build/Release/<libFile>`。因此在仓库根目录、任意子模块目录（`tela-fati-codec` 等，深度 1 级）或下一级子目录里启动 Java / JUnit 都能自动找到刚编好的原生库。
4. **JAR 内嵌资源自解压**：读取 classpath 资源 `/native/<platformId>/<libFile>`：
   - 解压目标目录为 `${java.io.tmpdir}/tela-audio-native/<ABI_VERSION_HEX>/<contentHash>/<platformId>/`（`contentHash` 为 JAR 内原生库 SHA-256 的前 16 个十六进制字符，同 ABI 升级后不会误用旧库）；
   - 若目标文件尚不存在：先复制到带当前进程 PID 后缀的临时文件 `tela_audio.dll.<pid>.tmp`，再尝试 `ATOMIC_MOVE + REPLACE_EXISTING` 原子改名为目标文件（不支持原子文件系统时回退普通 `REPLACE_EXISTING` move）。若改名时 Windows 提示文件已被另一个并发启动的 JVM 锁定，则删除自己的临时文件并直接复用已落盘的那份——**多进程同时首次启动同一 fat jar 不会互相踩坏 DLL**。
   - 若目标文件已存在则直接使用：缓存目录带二进制内容哈希，只有完全相同的 native 二进制才共享同一缓存目录，同 ABI 重编后也不会误用旧副本（无需手动清缓存）。
5. **系统库路径兜底**：`System.loadLibrary("tela_audio")`（等价查找 `java.library.path` 中的 `libtela_audio.so` / `tela_audio.dll` 等），再用 `NativeLibrary.getInstance("tela_audio")` 获取句柄供 Direct Mapping 注册。

第 4/5 步得到库句柄后，统一执行 `Native.register(TelaAudioLibrary.class, lib)`（JNA Direct Mapping），随后立刻调用 `TelaAudioLibrary.ta_abi_version()` 与 Java `ABI_VERSION`（`0x00010000`）比对：不一致立即抛 `UnsatisfiedLinkError`，错误信息明确指出 `native=0x...` 与 `java=0x...`，提示你重新构建 native 库（常见于：拉取了新代码只跑了 `mvn test` 而没重跑 `build-native`）。

---

## 平台标识与多平台分发策略

### `platformId()` 映射规则

`NativeAudio.platformId()` 基于 `os.name` 与 `os.arch` 规范化：

| 操作系统 | CPU 架构 (`os.arch` 含) | `platformId()` 输出 | 动态库文件名 |
| --- | --- | --- | --- |
| Windows | `amd64` / `x86_64` | `windows-x86_64` | `tela_audio.dll` |
| Windows | `aarch64` / `arm64` | `windows-aarch64` | `tela_audio.dll` |
| Linux | `amd64` / `x86_64` | `linux-x86_64` | `libtela_audio.so` |
| Linux | `aarch64` / `arm64` | `linux-aarch64` | `libtela_audio.so` |
| macOS (Mac OS X / Darwin) | `x86_64` / `amd64` | `osx-x86_64` | `libtela_audio.dylib` |
| macOS | `aarch64` / `arm64` | `osx-aarch64` | `libtela_audio.dylib` |

**易混淆点**：sherpa-onnx 的 Maven 坐标后缀用的是 `win-x64`、`win-arm64`、`osx-x64`、`osx-aarch64`（见 `tela-fati-bom/pom.xml`），与 TelaFati 自己的 `platformId` 是两套独立命名，不要互相替换字符串。

### 常见分发方案（含 Maven classifier 与全平台 uber jar）

默认情况下，无 `classifier` 的 `tela-fati-codec` 主 jar **保持不变**：只内嵌当前构建平台的 `/native/<当前平台>/...`。在此之上，项目内置 `-Pnative-classifiers` profile 与一键脚本 `scripts/package-native-classifiers.sh` 产出 **6 个单平台 classifier jar** 与 **1 个全平台合一 `all` uber-native jar**。

1. **单平台自包含 jar / fat jar（日常开发默认）**：
   在目标平台上运行 `scripts/build-native.sh` 后执行 `./mvnw clean package`，`tela-fati-codec` 主 jar 内自带 `/native/<当前平台>/...`。把 `tela-fati-examples` 打出的 fat jar 拷到同 OS/同 CPU 架构的另一台机器（无需源码、无需 cmake、无需安装任何 C 依赖），直接运行：
   ```bash
   java --enable-native-access=ALL-UNNAMED -jar tela-fati-examples-1.0.0-rc1.jar --tela.fati.demo.codec=true
   ```
   应用会把 `tela_audio` 释放到临时目录并加载运行。
2. **Maven `classifier` 平台包与全平台合一 `all` 包（跨平台分发推荐）**：
   - **输入目录约定**：准备一个根目录 `<dist>`，下面按 `<dist>/<platformId>/<动态库文件名>` 放好 6 个平台各自原生编译出的 `tela_audio` 动态库（6 个目录名分别为 `windows-x86_64`、`windows-aarch64`、`linux-x86_64`、`linux-aarch64`、`osx-x86_64`、`osx-aarch64`）。
   - **一键打包（或本地 install 到 Maven 仓库）**：
     ```bash
     # 打包并在 target 下自检 7 个 jar（不执行 clean）
     bash scripts/package-native-classifiers.sh <dist>
     # 或者同时安装进本地 Maven 仓库（~/.m2），供 <classifier> 坐标直接引用
     bash scripts/package-native-classifiers.sh <dist> --install
     ```
     脚本会先校验 6 个平台库文件都存在且非空，再执行 `./mvnw -pl tela-fati-codec -am package -DskipTests -Pnative-classifiers`（加 `--install` 时改为 `install`），最后用 `jar tf` 逐个断言：每个单平台 jar 含全部 Java `.class` 与目标 `native/<platformId>/` 且**不含其它平台目录**；`all` jar 含全部 Java `.class` 与全部 6 个平台库。脚本绝不往 `target/classes` 写多平台 native（使用 `target/native-classifier-staging/<key>` 隔离暂存目录再交由 `maven-jar-plugin` 的 `<classesDirectory>` 打包），所以**不会污染默认主 jar**。
   - **消费方式（重要）**：每个 classifier jar 都是**完整的 codec jar**（包含全部 Java 类与 `META-INF`），因此只需声明**一条**带 `<classifier>` 的依赖即可编译+运行：
     ```xml
     <!-- 方式 A：全平台合一 uber-native jar（拷到任何支持平台都能直接跑） -->
     <dependency>
         <groupId>io.github.lincanyitse</groupId>
         <artifactId>tela-fati-codec</artifactId>
         <classifier>all</classifier>
     </dependency>

     <!-- 方式 B：仅目标平台（如 linux-aarch64）的 classifier jar，体积更小 -->
     <!--
     <dependency>
         <groupId>io.github.lincanyitse</groupId>
         <artifactId>tela-fati-codec</artifactId>
         <classifier>linux-aarch64</classifier>
     </dependency>
     -->
     ```
     运行时 `NativeAudio` **零改动**：第 4 步从 classpath 读取 `/native/<当前平台>/<lib>` 并原子解压到 `${java.io.tmpdir}/tela-audio-native/<ABI_HEX>/<contentHash>/<platformId>/` 加载。由于 `<classifier>` 依赖仍共用主 POM，`tela-fati-core` 与 `jna` 传递依赖照常解析。
   - **sherpa 本地模型全平台 fat jar 说明**：`classifier=all` 解决的是自研 `tela_audio` 编解码库的全平台分发；若还要在**同一个 examples fat jar** 里运行全平台 **sherpa-onnx 本地模型推理**，仍需在打包 examples 时加 `-Pall-natives`（先执行 `bash scripts/install-sherpa-onnx.sh all`）。GitHub Releases 里的 `-all` examples fat jar 内嵌了全 6 平台 `tela_audio`（编解码演示跨平台可跑），sherpa native 仍默认带构建平台版本以控制体积。
3. **外置 native 目录 + JVM 参数（便于热替换与多进程共享）**：
   分发一个包含 `native-bin/windows-x86_64/tela_audio.dll` 等目录的压缩包，启动脚本显式传：
   ```bash
   java -Dtela.audio.native.path=/opt/telafati/native-bin/linux-x86_64 \
        --enable-native-access=ALL-UNNAMED -jar app.jar
   ```
   这在需要替换 LGPL 组件版本（见 [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md#12-lgpl-21-or-later-边界说明libsoxr--libmp3lame)）时尤其方便。

---

## 通过 Tag 自动发布 Releases

仓库内置 `.github/workflows/release.yml`，用于在推送版本 tag 时自动构建并发布 GitHub Releases，无需手工逐个平台打包上传。

### 触发方式

1. **推送 tag 自动触发（推荐）**：tag 名以 `v` 开头（匹配 `'v*'`）：

   ```bash
   git tag v1.0.0
   git push origin v1.0.0
   ```

   > **发版前请注意**：产物文件名会使用 tag 名（如 `v1.0.0-rc1`），jar 内部版本取各模块 `pom.xml` 中的 `<version>`。打 tag 前请将根 `pom.xml`、各子模块 `pom.xml` 及 BOM 引用中的版本改为与 tag 去掉 `v` 前缀后一致的版本号（当前为 `1.0.0-rc1`），并跑通 `verify`。发布工作流会校验 tag 与 pom 版本一致且不是 SNAPSHOT。

2. **GitHub 网页手动触发（补发已有 tag）**：在 Actions -> `release` -> **Run workflow** 中填入一个**远端已存在**的 tag 名称（`workflow_dispatch` 输入项 `tag`）。工作流会检出该 tag 对应的代码来构建与发布；`--verify-tag` 会校验 tag 在远端存在。

### 构建与发布流程

工作流分为两个阶段，后一阶段依赖前一阶段全部成功：

1. **原生矩阵构建 `native-packages`**（6 个 GitHub 托管原生架构 runner 并行，均跑通 `test_ta`）：

   | Runner 标签 | 对应 `platformId` | 原生库文件名 | 原生编译方式 |
   | --- | --- | --- | --- |
   | `windows-latest` | `windows-x86_64` | `tela_audio.dll` | `bash scripts/build-native.sh`（MinGW） |
   | `ubuntu-latest` | `linux-x86_64` | `libtela_audio.so` | `bash scripts/build-native.sh` |
   | `macos-15-intel`（Intel） | `osx-x86_64` | `libtela_audio.dylib` | `bash scripts/build-native.sh` |
   | `macos-15`（Apple Silicon） | `osx-aarch64` | `libtela_audio.dylib` | `bash scripts/build-native.sh` |
   | `ubuntu-24.04-arm` | `linux-aarch64` | `libtela_audio.so` | `bash scripts/build-native.sh`（ARM64 原生 gcc） |
   | `windows-11-arm` | `windows-aarch64` | `tela_audio.dll` | `scripts/build-native.ps1 -Generator "Visual Studio 17 2022" -Arch ARM64`（MSVC ARM64） |

   每个矩阵任务都会执行：
   - 编译原生库并**在本机原生执行 `test_ta`**（SHA256 校验第三方源码），不伪造未实跑的交叉编译二进制。
   - 生成原生库 zip `tela-fati-native-<tag>-<platformId>.zip`（含动态库、`LICENSE`、`NOTICE`、`THIRD_PARTY_NOTICES.md` 和 `README-native.txt`），同时把 `<platformId>/<libFile>` 标准目录布局一起放入上传 artifact `native-<platformId>`，供汇总阶段组装多平台包。
   - **Windows ARM64 编译注意事项**：w64devkit 的 MinGW gcc 目标三元组固定为 x86_64，只能产 x64 DLL；因此 Windows ARM64 必须使用 MSVC 生成器并传 `-Arch ARM64`（透传 CMake `-A ARM64`）。`scripts/build-native.ps1` 新增 `-Arch` 参数支持；`native/CMakeLists.txt` 中 `test_ta` 的 GNU 链接参数 `-Wl,--exclude-libs,ALL` 已限定为 `if(MINGW)`（此前无条件 `if(WIN32)` 会导致 MSVC `link.exe` 报错），不影响 ABI。
   - 日常 `push`/`PR` 门禁 `build.yml` 仍只跑 3 平台以节省 Actions 分钟（注意：私有仓库的 ARM64 runner 消耗计费分钟，公开仓库免费）。

2. **门禁与发布 `publish-release`**（`ubuntu-latest`）：
   - 依次执行 `scripts/check-docs.sh`、`scripts/install-sherpa-onnx.sh auto`、以及**全量门禁 `./mvnw -B -ntp clean verify`**（全部 Java 测试 + Spotless + Checkstyle + 示例 fat jar 打包）。任何门禁失败都不会创建 Release。
   - 下载 6 个 `native-*` artifact 合并到独立目录 `build/native-artifacts/`（与发布目录 `release-assets/` 严格分离，避免平台子目录混入哈希清单），随后运行 `bash scripts/package-native-classifiers.sh build/native-artifacts`（不带 `clean`、用 reactor `-am` 从当前源码打包，避免 `.m2` 旧 jar），产出并通过 `jar tf` 自检 **6 个平台 classifier jar + 1 个 `all` jar**。
   - 全平台合一示例 fat jar：用 `jar uf` 往 `clean verify` 已 repackage 的示例 fat jar 中追加 `BOOT-INF/classes/native/<platformId>/...` 全 6 平台 `tela_audio`，命名为 `tela-fati-examples-<tag>-all.jar`（替代旧版只含 linux 的 `-linux-x86_64.jar` 命名；内部 sherpa native 仍默认是构建平台版本）。
   - **发布前真实隔离冒烟自检**（不只检查文件名）：在全新临时目录与干净 `java.io.tmpdir`（不依赖 `-Dtela.audio.native.path`、不在仓库工作目录内）分别对 `-all.jar` 和 `-linux-x86_64.jar` 启动独立 JVM 跑 Opus 编解码往返，验证能从 jar 内解压加载原生库；并直接 `-jar` 启动 `tela-fati-examples-<tag>-all.jar` 跑 `--tela.fati.demo.codec=true` 验证全平台 fat jar 可正常启动。
   - 最终 `release-assets/` 包含：
     - 6 个原生库压缩包：`tela-fati-native-<tag>-<platformId>.zip`（含动态库、`README-native.txt`、`LICENSE`/`NOTICE`/`THIRD_PARTY_NOTICES.md` 及 `licenses/` 许可证目录）；
     - 7 个完整 codec jar：`tela-fati-codec-<tag>-<platformId>.jar`（6 个，与 Maven `<classifier>` 同名后缀）与 `tela-fati-codec-<tag>-all.jar`（全平台合一 uber-native jar）；
     - 1 个全平台合一示例 fat jar：`tela-fati-examples-<tag>-all.jar`；
     - LGPL 对应源码归档：`soxr-*.tar.gz`、`lame-*.tar.gz`（版本取自 `native/cmake/deps.sha256` 对应记录，文件取自本次发布构建已校验的依赖缓存）；
     - `LICENSE`、`NOTICE`、`THIRD_PARTY_NOTICES.md`、`licenses/` 下的第三方许可证全文（平铺放在 `release-assets/` 根目录，保证目录内只有普通文件）与 `SHA256SUMS.txt`（对目录内全部普通文件用 `sha256sum` 生成）。
   - 使用 GitHub runner 预装的官方 **`gh` CLI**（`gh release create --verify-tag --generate-notes`）创建 Release 并上传 `release-assets/` 下所有文件：
     - tag 含 `-`（如 `v1.0.0-rc.1`）时自动追加 `--prerelease` 标记为预发布版本；
     - `--generate-notes` 自动根据提交与 PR 生成 Release Notes；
     - **幂等与覆盖安全**：如果该 tag 的 Release 已存在，`gh release create` 会失败退出而**不会覆盖或删除已有 Release**。确需重发时，请先在 GitHub Releases 页面删除该 Release（保留 tag）后重跑 workflow。

### 权限与供应链安全

- Workflow 顶层默认 `permissions: contents: read`（构建矩阵只有只读权限）；仅 `publish-release` 任务显式声明 `permissions: contents: write` 用于创建 Release，凭证来自 GitHub 自动注入的 `github.token`（环境变量 `GH_TOKEN`）。
- 发布步骤使用官方 `gh` CLI 与官方 `actions/checkout` / `actions/setup-java` / `actions/upload-artifact` / `actions/download-artifact`，不依赖第三方 Release Action，也不打印或硬编码任何 PAT。
- 本地手动预览发布产物：可以先在本地执行 `scripts/build-native.sh` 与 `./mvnw -B clean verify` 确认门禁全绿，再手工打包同样的文件名并计算 `sha256sum`，无需在本地运行 `gh`（除非你已用 `gh auth login` 自行登录并有明确发布意图）。

---

## 构建常见问题排查



| 现象 / 报错 | 原因 | 解决办法 |
| --- | --- | --- |
| `Could not resolve dependencies ... com.k2fsa.sherpa.onnx:sherpa-onnx-jvm:jar:2.0.3` | sherpa jar 不在 Maven Central，本地仓库还没装 | 运行 `bash scripts/install-sherpa-onnx.sh auto`（Git Bash），或在 PowerShell 跑 `scripts/install-sherpa-onnx.ps1`；确认安装路径就是 `JAVA_HOME`/Maven 实际读取的本地仓库（`./mvnw help:evaluate -Dexpression=settings.localRepository -q -DforceStdout` 查看） |
| `[deps] ... SHA256 mismatch` | 缓存归档损坏、之前下载中断残留、或升级版本忘了改 `deps.sha256` | 核对 `deps.env` 版本与 `deps.sha256` 是否对应；若缓存损坏，删除报错信息里指出的缓存文件后重跑（重下仍走 SHA256 校验） |
| `cmake` 报 `Compatibility with CMake < 3.5 has been removed` 或 `add_subdirectory` 老依赖策略错误 | 本机 CMake 版本 >= 4.0 | 项目 `ThirdParty.cmake` 已设置 `CMAKE_POLICY_VERSION_MINIMUM=3.5`，并使用 `-Wno-deprecated -Wno-policy`；如果你是手写外部脚本直接 `add_subdirectory(native)` 绕过了 `ThirdParty.cmake` 顺序，请在 `add_subdirectory` **之前**设置该变量。直接用项目自带脚本即可规避 |
| MinGW 下 CMake 报 `The C compiler ... is not able to compile a simple test program` | CMake `CompilerIdC` 编译出的测试 exe 依赖 `libgcc_s_seh-1.dll` / `libwinpthread-1.dll`，在临时编译目录 PATH 找不到 | 项目脚本已传 `-DCMAKE_C_COMPILER_WORKS=TRUE -DCMAKE_C_COMPILER_ID=GNU` 并在 PATH 前置 w64devkit `bin`；手动调 CMake 时同样加上这两个参数或确保 w64devkit `bin` 在 PATH 最前 |
| `scripts/build-native.sh` 报找不到 `cmake` | 未安装 CMake/w64devkit 且不在默认探测目录 | 安装 [w64devkit](https://github.com/skeeto/w64devkit) 到 `%USERPROFILE%\Softwares\w64devkit`，或 `export W64DEVKIT_HOME=/path/to/w64devkit`，或把 cmake/gcc 所在目录加进 `PATH` |
| `test_ta` 编译告警失败（`-Werror`） | 自有 C 代码有未用变量、符号比较类型不一致、未使用静态函数等 | 按告警行号修正 `native/src/` 自有代码；第三方库的告警已在第三方 target 上单独配置抑制，不应改第三方源码 |
| Linux 编译 Speex 报 `speex_config_types.h: No such file or directory` | 非 Windows/Apple 平台会包含 CMake 生成的类型头，但 `ta_speex` 未把 `_deps/gen/include/speex` 加入搜索路径 | 使用仓库内 `scripts/build-native.sh`；不要删掉 `ThirdParty.cmake` 里给 `ta_speex` / `ta_speexdsp` 增加的 `${TA_GEN_INCLUDE_DIR}/speex` |
| 运行时报 `tela_audio ABI 不匹配: native=0x..., java=0x...` | 改了 `tela_audio.h` / 递增了 `ABI_VERSION` 后，只跑了 `mvn test` 没重编 C 库，加载了旧的 `native/build` 或临时目录旧 DLL | 重跑 `bash scripts/build-native.sh` 并 `./mvnw -B clean install`（注意 `-Dtela.audio.native.path` 若指向旧副本也会触发此报错，检查 JVM 参数）；若刚编完还报错，删除 `${java.io.tmpdir}/tela-audio-native` 缓存 |
| 运行时报 `无法加载自研音频 native 库 tela_audio` | JAR 里没打进 native 且工作目录也不在项目下 | 检查 `jar tf tela-fati-codec-1.0.0-rc1.jar \| grep native`；确认先执行过 `scripts/build-native`；或用 `-Dtela.audio.native.path` 显式指定库文件 |
| IntelliJ IDEA 里点绿三角跑 Demo 找不到 `tela_audio.dll` | IDE 默认 Working directory 可能被设为 `$MODULE_WORKING_DIR$`（模块子目录虽也在 5 级内通常能找到，但若把模块目录拷出去就不行），或没先编 native | 先在 Git Bash 跑 `scripts/build-native.sh`；Run Configuration 的 Working directory 设为项目根目录 `$PROJECT_DIR$`；VM options 可加 `-Dtela.audio.native.path=C:/.../native/build` 与 `--enable-native-access=ALL-UNNAMED` |
| `Native.register` 抛 `UnsatisfiedLinkError: Error looking up function 'ta_xxx'` | 头文件加了 `ta_xxx` 但 C 源文件没实现或忘了加 `TA_API`，或导出表未更新 | 检查 `native/src/` 是否有该函数实现（CMake 会自动把新 .c 加入则看是否 `file(GLOB ...)`——本工程显式列源文件列表时需在 `native/CMakeLists.txt` 补上源文件）；确认符号 `ta_` 前缀，重跑 `scripts/build-native.sh` 重新生成 `.def`/map |
| 下载第三方源码或 sherpa 时 GitHub 连接 reset / 超时 | 本机 DNS 解析出的 GitHub IP 不可达 | `scripts/install-sherpa-onnx.sh` 已内置 `--resolve` 官方 IP 回退（保留 TLS 验证）；CMake 的 `ta_fetch_archive` 已内置多个官方镜像 URL（`downloads.xiph.org`、`codeload.github.com`、`downloads.sourceforge.net` 及 `netcologne.dl.sourceforge.net`）依次重试。若网络完全隔离，手动在联网机器下载后放入 `~/.cache/tela-audio-deps/`（C 依赖，文件名与清单一致）或 `~/.cache/tela-audio-deps/sherpa/`（sherpa zip/jar 且文件名匹配）再重跑脚本 |
