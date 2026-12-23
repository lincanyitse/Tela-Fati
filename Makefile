# Tela Fati 自研版便捷入口（Git Bash / Linux / macOS）
# 要求：JDK 21+（JAVA_HOME 指向 JDK 21 或更高版本）。Windows 纯 PowerShell 用户用 scripts/build-native.ps1 与 .\mvnw.cmd。

SHELL := bash
MVN := $(shell command -v mvn 2>/dev/null || echo ./mvnw)

.PHONY: all help bootstrap native sherpa test verify format docs-check build clean clean-native

all: help

help:
	@echo "Tela Fati (JNA + C wrapper 自研重写版, Java 21+)"
	@echo "  make bootstrap    : 一键构建 native C wrapper + 安装 sherpa 依赖 + Maven 全量构建测试"
	@echo "  make native       : 仅编译 C wrapper 动态库并运行 C 测试（native/build/）"
	@echo "  make sherpa       : 下载并安装 sherpa-onnx Java 依赖到本地 Maven 仓库"
	@echo "  make format       : Spotless 自动格式化 Java 源码与 POM"
	@echo "  make test         : 运行全部 Maven 单元与集成测试（不触发 verify 门禁）"
	@echo "  make verify       : 全量构建 + JUnit 测试 + Spotless/Checkstyle 门禁（与 CI 一致）"
	@echo "  make docs-check   : 校验 Markdown 链接、H1 标题、LF 换行与 docs 命名规范"
	@echo "  make build        : Maven 全量打包（跳过测试，不跑 verify 门禁）"
	@echo "  make clean        : 清理 Maven 构建产物"
	@echo "  make clean-native : 清理 native 构建目录"

bootstrap: native sherpa
	$(MVN) -B clean install

native:
	bash scripts/build-native.sh

sherpa:
	bash scripts/install-sherpa-onnx.sh auto

format:
	$(MVN) -B -ntp spotless:apply

test:
	$(MVN) -B test

verify:
	$(MVN) -B clean verify

docs-check:
	bash scripts/check-docs.sh

build:
	$(MVN) -B clean install -DskipTests

clean:
	$(MVN) -B clean

clean-native:
	rm -rf native/build
