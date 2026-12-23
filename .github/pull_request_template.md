## 变更说明

<!-- 简述改了什么、为什么改（动机/根因），关联的 Issue（如有）。 -->

## 影响面

- [ ] 纯 Java 逻辑（无 native ABI 变更）
- [ ] 新增或修改 `native/include/tela_audio.h`（已在下面确认 ABI 同步）
- [ ] 配置属性 / 装配条件变更
- [ ] 协议消息 / WebSocket 端点行为变更
- [ ] 构建脚本 / CMake / 依赖版本 / 打包方式变更

## 自检清单

- [ ] 已运行 `./mvnw -B -ntp spotless:apply`，并通过 `./mvnw -B clean verify`（Spotless check、Checkstyle check 零违规，所有 JUnit 测试通过）
- [ ] 新增或修复的行为有对应的自动化测试，测试不依赖外网、真实 API Key、本地模型或音频硬件
- [ ] **C ABI 同步（无 C 改动可勾选 N/A 并说明）**：改动导出函数、`TA_PARAM_*` 枚举、错误码时已同步 `TelaAudioLibrary.java`；不兼容 ABI 变更已同步递增 `TA_ABI_VERSION`（C 宏）与 `TelaAudioLibrary.ABI_VERSION` / `ABI_VERSION_HEX`，并在 `native/tests/test_ta.c` 增加覆盖
- [ ] 未引入被禁依赖（`opus-java`/`jlayer` 等；`core`/`local`/协议层未引入 Jackson 或第三方 HTTP 客户端）
- [ ] **文档同步**：已按 `CONTRIBUTING.md` 的代码-文档同步矩阵更新 `README.md` / `docs/` 对应页面，并通过 `bash scripts/check-docs.sh`
- [ ] 若升级 `deps.env` 中任何 C 依赖版本，已同步更新 `native/cmake/deps.sha256` 中的 SHA256（未绕过校验）
- [ ] Commit 信息符合 `type(scope): 中文描述` 规范，未混入无关重排改动

## 验证记录

<!-- 粘贴关键验证命令结果摘要，例如 test_ta 输出、相关模块测试结果或演示产物检查结论。 -->
