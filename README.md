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

## 当前进度

- [x] 多模块 Maven 骨架（parent 聚合 + bom + 8 个模块）
- [x] core：事件模型与引擎 SPI
- [ ] VAD / ASR / LLM / TTS 各能力 SPI 定义
- [ ] sherpa-onnx / Ollama 本地适配实现
- [ ] Spring Boot 自动装配与配置属性
