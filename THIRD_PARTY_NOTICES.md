# 第三方组件与许可证说明（THIRD_PARTY_NOTICES）

本项目源码主体以 **Apache License 2.0** 授权（见 `NOTICE`）。构建、打包或运行本项目产物时会使用或分发以下第三方组件，请在使用与再分发时一并遵守其许可证条款。

## 1. 内嵌进 `tela_audio` 原生动态库的 C/C++ 组件

`native/` 构建出的 `tela_audio`（Windows `tela_audio.dll`、Linux `libtela_audio.so`、macOS `libtela_audio.dylib`）以**静态链接**方式内嵌下列库，但 **不导出**它们的符号（导出表只包含 `ta_*`）。

| 组件 | 版本来源 | 许可证 | 用途 | 上游项目 |
| --- | --- | --- | --- | --- |
| libopus | `deps.env`（默认 1.5.2） | BSD 3-Clause | Opus 音频编解码 | https://gitlab.xiph.org/xiph/opus （https://www.opus-codec.org） |
| libsoxr | `deps.env`（默认 0.1.3） | **LGPL-2.1-or-later** | 高质量 PCM 采样率转换（重采样后端之一） | https://sourceforge.net/projects/soxr/ （https://github.com/chirlu/soxr） |
| Speex | `deps.env`（默认 1.2.1） | BSD 3-Clause（Revised BSD） | Speex NB/WB/UWB 窄带/宽带/超宽带编解码 | https://www.speex.org/ |
| SpeexDSP | `deps.env`（默认 1.2.1） | BSD 3-Clause（Revised BSD） | 重采样后端、预处理（降噪 / AGC / 去混响 / VAD） | https://www.speex.org/ |
| LAME (`libmp3lame`) | `deps.env`（默认 3.100） | **LGPL-2.1-or-later** | MP3 编码 | https://lame.sourceforge.io/ |
| minimp3 (`minimp3.h`) | 已 vendor 在 `native/third_party/minimp3.h` | **CC0 1.0**（公有领域贡献） | MP3 流式解码 | https://github.com/lieff/minimp3 |

### 1.1 BSD 3-Clause 许可证文本（libopus / Speex / SpeexDSP 通用条款要点）

上游版权归原作者所有（Xiph.Org Foundation / Jean-Marc Valin 等），授权条款为 BSD 3-Clause：
1. 源码再分发必须保留版权声明、本条件列表与免责声明；
2. 二进制再分发必须在随附文档和/或其他材料中复制版权声明、本条件列表与免责声明；
3. 未经事先书面许可，不得使用贡献者姓名或机构名称推广或背书衍生产品。

软件按“原样”提供，作者不承担任何明示或默示担保。完整许可证文本随源码与二进制分发，位于仓库 [`licenses/`](licenses/)（`opus-COPYING.txt`、`speex-COPYING.txt`、`speexdsp-COPYING.txt`），并打进各模块 JAR 的 `META-INF/licenses/`。

### 1.2 LGPL-2.1-or-later 边界说明（libsoxr / libmp3lame）

- libsoxr 与 libmp3lame 以 **GNU Lesser General Public License v2.1 or later** 授权。完整许可证文本见 [`licenses/soxr-COPYING.LGPL.txt`](licenses/soxr-COPYING.LGPL.txt) 与 [`licenses/lame-COPYING.txt`](licenses/lame-COPYING.txt)，以及 https://www.gnu.org/licenses/old-licenses/lgpl-2.1.html 。GitHub Release 同时附带对应源码归档 `soxr-0.1.3.tar.gz` 与 `lame-3.100.tar.gz`。
- 在本项目中，它们被静态链接进**独立的原生共享库 `tela_audio`**，Java 侧通过 JNA **在同一进程内**动态加载该共享库并调用其导出的 `ta_*` 函数，Java 业务代码不直接包含 libsoxr / LAME 头文件，也不导出其符号。
- 为便于下游满足 LGPL 关于可修改/可替换 LGPL 组件的义务，本项目提供完整的 C wrapper 源码（`native/`）与 CMake 构建脚本；下游可替换为自行编译的 libsoxr / libmp3lame 重新生成 `tela_audio` 共享库，通过 JVM 参数 `-Dtela.audio.native.path=<路径>` 指定加载替换后的动态库而无需重新编译 Java 代码。
- **零 LGPL 构建选项**：如对许可证有特殊合规要求，可在编译 `tela_audio` 时关闭 LGPL 组件：
  ```bash
  cmake -S native -B native/build -DTA_WITH_LAME=OFF -DTA_WITH_SOXR=OFF
  cmake --build native/build --config Release
  ```
  关闭后：
  - MP3 **编码**不可用（`TA_CODEC_MP3` encode 方向返回不支持）；MP3 **解码**仍可用（基于 CC0 的 minimp3，不受 LAME 开关影响）。
  - libsoxr 重采样后端不可用；`TA_RESAMPLE_AUTO` 会自动回退到 BSD 许可的 **SpeexDSP 重采样器**（只要保留默认开启的 `TA_WITH_SPEEX=ON`）。

### 1.3 minimp3 CC0 声明

`native/third_party/minimp3.h` 头部声明原文：
> To the extent possible under law, the author(s) have dedicated all copyright and related and neighboring rights to this software to the public domain worldwide. This software is distributed without any warranty. See <http://creativecommons.org/publicdomain/zero/1.0/>.

## 2. Java 运行时依赖

| 组件 | Maven 坐标 | 许可证 | 使用范围 | 上游 |
| --- | --- | --- | --- | --- |
| JNA (Java Native Access) | `net.java.dev.jna:jna:5.19.1` | **Apache-2.0 OR LGPL-2.1-or-later**（本项目选择 Apache-2.0 授权路径使用） | `tela-fati-codec` 直接映射调用 `tela_audio` | https://github.com/java-native-access/jna |
| sherpa-onnx (Java API 与 native jars) | `com.k2fsa.sherpa.onnx:sherpa-onnx-jvm:2.0.3`、`sherpa-onnx-native-lib-*` | Apache-2.0（其内部打包的 onnxruntime 等为 MIT / Apache-2.0 等宽松许可，随 sherpa 分发条款为准） | `tela-fati-local` 的可选本地 VAD / ASR / TTS / KWS 引擎 | https://github.com/k2-fsa/sherpa-onnx |
| Spring Boot / Spring Framework | `org.springframework.boot:*`（版本 4.1.3） | Apache-2.0 | `tela-fati-spring-boot-starter` 的自动装配与 WebSocket 服务端（`spring-boot-starter`、optional 的 `spring-boot-starter-websocket`） | https://spring.io/projects/spring-boot |

上述 sherpa-onnx jar 不在 Maven Central，通过 `scripts/install-sherpa-onnx.sh` / `.ps1` 从 k2-fsa 官方 GitHub Release 下载安装到本机 Maven 仓库。源码仓库本身不分发这些 jar；GitHub Release 中的 `tela-fati-examples-*-all.jar` 会把构建机平台的 sherpa-onnx 与 onnxruntime 一并打进 fat jar，使用者再分发该 fat jar 时需同时遵守 sherpa-onnx / onnxruntime 的许可证。

## 3. 仅构建期使用、不分发到运行产物的工具

- google-java-format（Apache-2.0）、Spotless Maven Plugin（Apache-2.0）：代码格式化，仅在开发/CI 构建期执行。
- Checkstyle / maven-checkstyle-plugin（LGPL-2.1+ / Apache-2.0）：静态代码检查，仅在构建门禁期执行，不进入任何运行时 JAR。
- Maven Wrapper（Apache-2.0，`only-script` 模式，仓库不含 wrapper jar）。

## 4. 第三方在线服务与协议说明

- **OpenAI Realtime API 形状**：`starter.realtime` 实现的是与 OpenAI Realtime API 兼容的事件协议子集（客户端->服务端 WebSocket），代码为本项目自研实现，不包含 OpenAI SDK 代码。“OpenAI”为其权利人商标，本项目与 OpenAI 无隶属或背书关系。
- **xiaozhi-esp32 WebSocket 协议**：`starter.xiaozhi` 按开源项目 xiaozhi-esp32 公开的 `docs/websocket_zh.md` 协议规范独立实现，不包含其固件或服务端源码。
- **Edge TTS（`EdgeTtsEngine` / `EdgeTtsToken`）**：通过公开 WebSocket 接口访问 Microsoft Edge 在线朗读服务，`EdgeTtsToken.java` 的令牌生成算法沿用原 Tela-Fati 项目的兼容实现（与 edge-tts 社区公开算法一致，测试向量在 `TokenAndModelFilesTest` 中自包含校验）。调用该服务需遵守微软相关服务条款；生产商用场景请自行评估合规性并优先选择自部署 TTS（如 sherpa-onnx VITS）。
