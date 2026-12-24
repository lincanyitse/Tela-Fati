# MQTT 模块与 Xiaozhi 多传输协议

本文说明自研纯 JDK MQTT 3.1.1 模块 `tela-fati-mqtt`（Broker / Client / 报文编解码）的使用方式，以及基于它实现的 xiaozhi MQTT + UDP 语音传输桥与 ESP32 真机对接参数。WebSocket 端的 v1/v2/v3 二进制帧细节见 [voice-pipeline-and-protocols.md](voice-pipeline-and-protocols.md#xiaozhi-esp32-服务端)。

## 目录

- [概览与设计边界](#概览与设计边界)
- [tela-fati-mqtt 编程式使用](#tela-fati-mqtt-编程式使用)
- [xiaozhi MQTT + UDP 传输桥](#xiaozhi-mqtt--udp-传输桥)
- [UDP 加密音频帧与序列号](#udp-加密音频帧与序列号)
- [ESP32 真机对接：NVS 与外部 OTA 参数](#esp32-真机对接nvs-与外部-ota-参数)
- [传输方式选型对比](#传输方式选型对比)

---

## 概览与设计边界

`tela-fati-mqtt` 是项目的第 12 个 Maven 模块（根包 `io.github.lincanyitse.telafati.mqtt`），**零第三方运行时依赖**（`pom.xml` 只有 JUnit 测试依赖）：

- 不依赖 Netty、Lombok、slf4j、Spring、Jackson；日志使用 JDK 内置 `java.lang.System.Logger`。
- 网络层基于 `java.net.Socket` / `ServerSocket` / `DatagramSocket`，利用 Java 21 虚拟线程（`Thread.ofVirtual()` 与 `Executors.newVirtualThreadPerTaskExecutor()`）处理阻塞读写。
- 支持 **MQTT 3.1.1（协议名 `MQTT`、协议级别 `4`）**。收到其它协议级别（如 MQTT 5 level 5）时，Broker 回 `CONNACK` 返回码 `1` 后关闭连接，避免与 MQTT 5 Properties 字段半兼容错位。
- 设计分层（报文 codec / Broker 仓储与状态机 / Client）参考了作者自有早期项目 JavIoT Nexus（`iot-nexus`）的分层思想，报文编解码与网络实现为纯 JDK 重写，并在重写中修正了旧实现的若干 MQTT 3.1.1 规范细节（通配符父级匹配、`SUBACK` 等长保序、`UNSUBACK` 仅 2 字节 packetId、投递 QoS 取 `min`、每个目标连接独立 packetId、同 clientId 重连原子接管与身份安全清理、单连接写锁防帧交错、密码不打印）。
- **会话模型为内存持久会话**：`cleanSession=false` 会话跨 TCP 断连保留订阅、在途 QoS 1/2 状态与有界离线消息队列，重连时回 `sessionPresent=true` 并按原 packetId 重发未确认 `PUBLISH`（`DUP=1`）/`PUBREL`；连接内对未确认 QoS 1/2 消息做指数退避重传。**Broker 进程重启后不保留任何会话状态（无磁盘落盘）**；离线保留消息存储（retained store）未实现（向既有订阅转发实时消息时按规范将 `retain` 置 0）。

### 为什么 UDP 音频走 MQTT 而不是 `/xiaozhi/v1/` WebSocket？

经核对 `78/xiaozhi-esp32` 官方固件源码：
- WebSocket 通道 `WebsocketProtocol::ParseServerHello` 硬性要求服务端 `hello` 的 `transport == "websocket"`，若服务端在 WebSocket 上回复 `transport: "udp"`，固件会报 `Unsupported transport` 并等待 10 秒超时失败。
- UDP 音频属于 `MqttProtocol`（MQTT + UDP 混合协议）：控制信令走 MQTT TCP，Opus 音频走 AES-128-CTR 加密的 UDP 数据报。因此 Tela Fati 提供独立的内嵌 MQTT Broker + UDP 网关来承载官方固件的 UDP 模式，与 `/xiaozhi/v1/` WebSocket 端点互不冲突。

---

## tela-fati-mqtt 编程式使用

### Maven 依赖

`tela-fati-mqtt` 不依赖项目其它模块，可单独引入（导入 `tela-fati-bom` 后无需写版本号）：

```xml
<dependency>
    <groupId>io.github.lincanyitse</groupId>
    <artifactId>tela-fati-mqtt</artifactId>
</dependency>
```

### 内嵌 Broker（`MqttServer`）

主要类型均在 `io.github.lincanyitse.telafati.mqtt.broker` 与 `io.github.lincanyitse.telafati.mqtt.codec` 包下：

| 类型 | 作用 |
| --- | --- |
| `MqttBrokerConfig` | 不可变 record 配置：`bindAddress`（默认 `0.0.0.0`）、`port`（默认 1883，`0` 为随机端口）、`maxPacketSize`（默认 1 MiB）、`maxConnections`（默认 1024）、`authenticator`、`connectTimeoutMillis`（默认 10000）、`maxOfflineMessages`（持久会话离线队列上限，默认 1024，0 不缓存）、`retryIntervalMillis`（默认 5000）、`maxRetryIntervalMillis`（默认 60000）、`maxRetryAttempts`（默认 5，0 不限）、`sessionExpiryMillis`（持久会话离线过期，默认 0 永不过期）；链式方法 `withPort`/`withBindAddress`/`withAuthenticator`/`withMaxOfflineMessages`/`withRetryPolicy`/`withSessionExpiryMillis`，旧 6 参构造器仍可用 |
| `MqttAuthenticator` | 函数式认证接口 `MqttAuthResult authenticate(MqttAuthContext ctx)`；`MqttAuthResult.allow()` 或 `MqttAuthResult.reject(returnCode, reason)` |
| `MqttServer` | `start()`（幂等）、`port()`（读取实际端口）、`sessionCount()`、`isRunning()`、`addListener(...)`、`close()`（幂等） |
| `MqttSession` | 会话句柄：`clientId()`、`remoteAddress()`、`localAddress()`、`isConnected()`、`publish(topic, payload, qos, retain)` **直发 PUBLISH 到该客户端 socket** |
| `MqttServerListener` | 可选回调 `onSessionOpened` / `onSessionClosed` / `onPublish(session, publish)` |
| `ClientRepository` / `SubscribeRepository` | 可插拔仓储接口，默认提供 `InMemoryClientRepository` / `InMemorySubscribeRepository` |
| `MqttPacketCodec` | 静态 `encode(MqttPacket)` 与 `decode(InputStream, maxPacketSize)`（流式精确读满一帧，天然处理半包粘包） |

行为保证：
- 首包非 `CONNECT` 立即断开；`KeepAlive > 0` 时读超时为 `1.5 * keepAlive` 秒，超时主动关闭；`PINGREQ` 立即回 `PINGRESP`。
- 支持 QoS 0/1/2：QoS 1 回 `PUBACK`；QoS 2 收到 `PUBLISH` 存 inflight 回 `PUBREC`，在收到 `PUBREL` 时才投递一次并回 `PUBCOMP`。
- **持久会话（`cleanSession=false`）与在途重试**：会话断连后保留订阅、在途 QoS 1/2 消息（含入站 QoS 2 待 `PUBREL` 状态）与有界离线队列（超过 `maxOfflineMessages` 丢最旧并 WARN）；重连回 `CONNACK(sessionPresent=true)` 并按原 packetId 重发 `PUBLISH`（`DUP=1`）/`PUBREL`，离线队列按原顺序以新 packetId 下发。连接内未确认消息按 `retryIntervalMillis` 起步、封顶 `maxRetryIntervalMillis` 指数退避重传，超过 `maxRetryAttempts` 丢弃该条并 WARN（不主动断开连接）；在途 id 耗尽时关闭连接。`cleanSession=true` 连接会清空旧持久会话与离线消息并回 `sessionPresent=false`；任何非恢复的新会话（`sessionPresent=false`，含顶替旧临时会话的 `cleanSession=false` 新会话）都不会继承被替换会话的订阅；持久会话在途项即使因 socket 写失败未发出也会保留到下次重连重发；`sessionExpiryMillis>0` 时后台定期清理离线超期的持久会话。所有状态仅存内存，Broker 重启即丢失。
- 向订阅者投递 QoS = `min(publishQos, maxMatchedSubQos)`（同一客户端多个重叠 filter 命中时合并为一条投递），`packetId` 由每个目标连接独立分配；`SUBSCRIBE` / `UNSUBSCRIBE` 返回结果与请求严格等长等序。离线持久会话仍参与订阅匹配，命中的 QoS&gt;0 消息入离线队列（离线期间以及连接已关闭但尚未 detach 的窗口内，QoS 0 不缓存；仅已接管连接但尚未完成恢复重发的短暂窗口内，QoS 0 也会入队并随恢复报文之后按序发出）。重连恢复期间会话保持未就绪直到全部恢复报文写出完成，保证重发与离线队列严格先于恢复窗口内新到的投递。
- 同 `clientId` 重连：原子踢掉旧 socket 接管新连接；旧连接的延迟断开清理通过实例身份判断不会误删新会话或新订阅。持久会话被同 clientId 新连接接管时复用原会话状态（保留在途/离线/入站 QoS 2 与订阅）。

示例（启动随机端口 Broker、配置认证与监听器）：

```java
import io.github.lincanyitse.telafati.mqtt.broker.MqttAuthResult;
import io.github.lincanyitse.telafati.mqtt.broker.MqttBrokerConfig;
import io.github.lincanyitse.telafati.mqtt.broker.MqttServer;
import io.github.lincanyitse.telafati.mqtt.broker.MqttServerListener;
import io.github.lincanyitse.telafati.mqtt.broker.MqttSession;
import io.github.lincanyitse.telafati.mqtt.codec.MqttPacket;
import java.nio.charset.StandardCharsets;

MqttBrokerConfig cfg = MqttBrokerConfig.defaults()
        .withBindAddress("0.0.0.0")
        .withPort(1883)
        .withAuthenticator(ctx -> "secret-token".equals(ctx.username())
                ? MqttAuthResult.allow()
                : MqttAuthResult.reject(5, "unauthorized"));

MqttServer server = new MqttServer(cfg);
server.addListener(new MqttServerListener() {
    @Override
    public void onPublish(MqttSession session, MqttPacket.Publish publish) {
        // 演示直接给来源客户端回一条消息（topic 由业务约定）
        if ("device/cmd".equals(publish.topic())) {
            session.publish("device/ack", "ok".getBytes(StandardCharsets.UTF_8), 0, false);
        }
    }
});
server.start();
int boundPort = server.port(); // 实际监听端口
// 使用完毕后：server.close();
```

### 客户端（`MqttClient`）

`io.github.lincanyitse.telafati.mqtt.client.MqttClient` 用 `MqttClientOptions`（不可变 record，静态工厂 `of(host, port, clientId)` + `withXxx` 链式覆盖）配置：

```java
import io.github.lincanyitse.telafati.mqtt.client.MqttClient;
import io.github.lincanyitse.telafati.mqtt.client.MqttClientOptions;
import java.nio.charset.StandardCharsets;

MqttClientOptions opts = MqttClientOptions.of("127.0.0.1", 1883, "client-001")
        .withUsername("device-user")
        .withPassword("device-pass")
        .withKeepAliveSeconds(30)
        .withAutoReconnect(true); // 可选：断线后 1s 起步、封顶 30s 指数退避重连并自动恢复订阅

try (MqttClient client = new MqttClient(opts)) {
    client.setMessageListener((topic, payload) -> {
        String text = new String(payload, StandardCharsets.UTF_8);
        // 处理下行消息
    });
    client.connect();
    int grantedQos = client.subscribe("devices/p2p/aa_bb_cc_dd_ee_ff", 1);
    client.publish("device-server", "{\"type\":\"ping\"}".getBytes(StandardCharsets.UTF_8), 0, false);
    client.disconnect(); // 主动断开不会触发 autoReconnect
}
```

补充说明：
- `subscribe`（同步等 `SUBACK`）、`unsubscribe`（等 `UNSUBACK`）、`publish`（QoS 1 等 `PUBACK`、QoS 2 完成四步握手）内部均按**自增唯一 `packetId`** 关联 Future 匹配确认帧，支持并发调用。
- **持久会话与在途重发**：`withCleanSession(false)` 时 `sessionPresent()` 返回最近一次 `CONNACK` 的会话标志（`cleanSession=true` 时恒 `false`）；断连且开启 `autoReconnect` 时保留未确认出站消息，重连若 `sessionPresent=true` 则跳过重复 `SUBSCRIBE` 并按原 packetId 重发 `PUBLISH`（`DUP=1`）/`PUBREL`，否则立即以异常完成断连期间保留的在途 `publish` 等待 future（不会干等超时）、丢弃旧在途并重新订阅。客户端入站 QoS 2 对重复 `PUBLISH`（同 packetId）仅回 `PUBREC` 不重复通知，收到 `PUBREL` 才投递一次并回 `PUBCOMP`。
- 需要 TLS 时通过 `opts.withSslSocketFactory(SSLSocketFactory.getDefault())`（或自定义工厂）传入，典型 TLS 端口为 8883。
- `connect()` 被拒绝时抛中文 `IllegalStateException`（含返回码含义说明），异常消息与 `toString()` 绝不包含密码明文。

---

## xiaozhi MQTT + UDP 传输桥

`starter` 对 `tela-fati-mqtt` 声明 `<optional>true</optional>` 依赖，通过 `XiaozhiMqttAutoConfiguration` 条件装配：

- **开关**：`tela.fati.xiaozhi.mqtt.enabled=true`（默认 `false`）。与 `tela.fati.xiaozhi.enabled`（WebSocket 端点）互相独立——可以只开 MQTT+UDP、只开 WebSocket，或两个同时开启。
- **前置条件**：classpath 存在 `io.github.lincanyitse.telafati.mqtt.broker.MqttServer`（`tela-fati-mqtt`）与 `io.github.lincanyitse.telafati.local.PcmTtsEngine`（`tela-fati-local`，会话核心用它归一化下行 PCM，与 WS 端点同一守卫条件），且容器内具备 VAD / ASR / LLM / TTS 四引擎 Bean。`tela-fati-examples` fat jar 已内置 `tela-fati-mqtt`；基于 `tela-fati-spring-boot-starter` 自建的 Spring Boot 应用由于 `mqtt` 是 optional 依赖，需要在自己的 `pom.xml` 中显式声明 `tela-fati-mqtt`（版本由 BOM 管理；`local` 若未用 BOM 之外默认引入也需自行声明）。
- **并发配额**：与 Realtime、Xiaozhi WebSocket **共享同一个 `EngineSessionGuard`**（默认 `tela.fati.max-sessions=1`）。一个设备 MQTT 连接建立起一条 UDP 语音会话后占用一个 permit，直到 `goodbye`、MQTT TCP 断开或网关关闭才释放（多次并发关闭路径通过原子标志保证只释放一次）。
- **类加载安全**：`tela-fati-mqtt` 未引入 classpath 时，即使配置了 `enabled=true`，`@ConditionalOnClass(name = ...)` 也会直接跳过网关 Bean 创建，不影响应用启动（有对应自动化测试覆盖）。
- **认证优先级**：容器内唯一的自定义 `MqttAuthenticator` Bean > 静态配置的 `username`/`password`（任一非空即启用 `MessageDigest.isEqual` 常量时间比较，失败回 `CONNACK` 返回码 `4`）> 都未配时匿名放行并在启动日志打印 WARN 提醒。匿名模式仅建议本机调试使用。

### 配置项（`tela.fati.xiaozhi.mqtt.*`）

| 属性 | 类型 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `tela.fati.xiaozhi.mqtt.enabled` | boolean | `false` | 是否启动内嵌 MQTT Broker 与 UDP 音频网关 |
| `tela.fati.xiaozhi.mqtt.bind-address` | String | `0.0.0.0` | MQTT TCP 与 UDP Socket 共同绑定地址（纯本机调试可设 `127.0.0.1`） |
| `tela.fati.xiaozhi.mqtt.port` | int | `1883` | MQTT 3.1.1 TCP 监听端口（`0` 表示随机端口） |
| `tela.fati.xiaozhi.mqtt.udp-port` | int | `8884` | UDP 音频监听端口（`0` 表示随机端口） |
| `tela.fati.xiaozhi.mqtt.public-host` | String | 未设置 | 下发给设备的 `udp.server`（公网 IP 或域名/IP）。公网、NAT 或 Docker 端口映射场景**强烈建议显式配置**；留空自动取该 MQTT 连接的服务端本地网卡地址 |
| `tela.fati.xiaozhi.mqtt.username` | String | 未设置 | 静态 MQTT 用户名（与 `password` 任一非空即开启校验） |
| `tela.fati.xiaozhi.mqtt.password` | String | 未设置 | 静态 MQTT 密码 |
| `tela.fati.xiaozhi.mqtt.reply-topic` | String | 未设置 | 下行 JSON 的 MQTT PUBLISH topic 模板，支持 `{clientId}`、`{mac}` 占位符；留空默认 `devices/p2p/<mac下划线>` |

`reply-topic` 默认推导规则：若设备 MQTT `clientId` 含 `@@@`（如官方 OTA 下发的 `GID_default@@@11_22_33_44_55_66@@@<uuid>`），取第 2 段作为设备 MAC 段；否则用整个 `clientId`；再把 `:` 替换为 `_` 拼成 `devices/p2p/<mac下划线>`。

YAML 启用示例（局域网内测试，无鉴权）：

```yaml
spring:
  main:
    web-application-type: servlet

tela:
  fati:
    max-sessions: 4
    xiaozhi:
      mqtt:
        enabled: true
        bind-address: 0.0.0.0
        port: 1883
        udp-port: 8884
        public-host: 192.168.1.100   # 改成服务端在设备所在网络可达的 IP
        username: esp32
        password: change-me-please
```

> 防火墙需同时放行 MQTT TCP（默认 1883）与 UDP（默认 8884）端口；若外部端口映射与监听端口不同（如公网映射 28884 -> 内网 8884），当前下发的是监听端口，建议保持映射前后端口一致或使用 1:1 直通映射。

---

## UDP 加密音频帧与序列号

依据官方 `mqtt_protocol.cc` 与官方网关 `app.js`，UDP 音频数据报格式为 **16 字节明文头 + AES-128-CTR 密文**，**该 16 字节头同时作为本包的 IV**：

| 字节偏移 | 长度 | 字段 | 说明 |
| --- | --- | --- | --- |
| `0` | 1 | `type` | `0x01` 表示音频；非 `0x01`（如 `0x02`/`0x03` 探活包）直接忽略 |
| `1` | 1 | `flags` | `0` |
| `2` | 2 | `payload_len` | 大端 `uint16`，密文长度；必须满足 `16 + payload_len == 数据报长度`，否则整包丢弃 |
| `4` | 4 | `ssrc` | 大端 `uint32` 会话流标识（来自服务端下发 `nonce` 的 bytes 4..7，服务端按它路由多设备共享同一 UDP 端口） |
| `8` | 4 | `timestamp` | 大端 `uint32` 毫秒时间戳（下行按服务端累计媒体时间戳递增） |
| `12` | 4 | `sequence` | 大端 `uint32` 序列号，从 1 开始递增 |
| `16` | N | 密文 | `AES/CTR/NoPadding`（16 字节 key，IV = 前 16 字节头），**每包独立初始化密码器与 IV**，非跨包连续流 |

细节约定：
- 服务端下发 `hello` 里的 `nonce` 为 16 字节 hex（32 字符）：首字节固定 `0x01`、bytes 2..3 为 0、bytes 4..7 为会话 `ssrc`、其余为 0。固件发送上行 UDP 包时会原样保留 nonce 的 `type` 与 `ssrc` 字段，只覆写长度、时间戳与序列号，因此服务端用 `ssrc` 即可精确定位会话与密钥。
- 服务端不声明 `features.udp_probe: true`，因此官方固件自动进入兼容的 **legacy UDP 通道**（本模块未实现 `udp_probe` 的 HMAC PING/PONG 探活）。
- 接收序列号去重：按无符号 32 位比较，凡 `sequence <= 已收到的最大 sequence` 的旧包/重放包直接丢弃；乱序跳号（大于最大值）正常接收。去重水位仅在**解密与会话投递均成功**后才推进，避免伪造/损坏的高序列号包抬高水位导致后续合法包全被丢弃。
- 下行回程地址学习：服务端在收到某会话第一个合法 UDP 上行包后记录其源 `IP:port`；后续上行包只要序列号更新且 AES-128-CTR 解密与投递成功即刷新回程地址（兼容 NAT 重绑/网络切换导致的源 IP 或端口变化），解密失败、重复/过期序列号或投递异常的包既不推进去重水位也不改变回程地址；未学到回程地址前不下发 UDP 音频（与官方网关 `if (!udp.remoteAddress) return;` 行为一致；正常语音交互设备先上行音频即会学到地址）。

控制信令生命周期：
- 设备在 MQTT 上发布 `{"type":"hello","version":3,"transport":"udp",...}`（任意 topic 均可，桥按「哪个 MQTT 连接发来的」归属设备）；服务端生成随机 16 字节 `key` 与 `nonce`，经该 MQTT 连接直发一条 `qos=0` 的 PUBLISH 到 `replyTopic` 回复 `{"type":"hello","version":3,"transport":"udp","session_id":"...","udp":{"server","port","encryption":"aes-128-ctr","key","nonce"},"audio_params":{...}}`。
- 下行 JSON（`stt`/`llm`/`tts` 等）同样**直接往该设备 MQTT 会话 socket 发 `PUBLISH` 到 `replyTopic`**（与官方网关一致）。MQTT 订阅过滤发生在 Broker 侧，只要 PUBLISH 到达设备 socket，ESP-IDF `esp-mqtt` 就会触发 `MQTT_EVENT_DATA` 交给协议层解析，因此即使固件不主动发 `SUBSCRIBE` 也能收到（我们 Broker 同时仍完整支持标准 `SUBSCRIBE`/`SUBACK`）。
- 同一 MQTT 连接重复发 `hello` 时，先关闭旧语音会话与旧 UDP 映射（释放旧 guard），再建立新会话，不会泄漏。
- 设备发 `{"type":"goodbye","session_id":"..."}` 时关闭该语音会话并释放 guard，**服务端不回发 `goodbye`**（遵循官方防 ping-pong 约定）；MQTT TCP 断开时同样自动清理。

语音对话核心（`XiaozhiSession`）与 `/xiaozhi/v1/` WebSocket **完全共用**：`manual` / `auto` / `realtime` 三种 `listen` 模式、唤醒词门控、`abort` 打断、Opus 解码自适应采样率、下行按 `pacing-ms` 节流的 `tts start` / `stop` 行为与 WebSocket 一致。`tts sentence_start` 字幕消息目前尚未由会话状态机下发。`manual` 模式上行音频缓冲上限为 60 秒（重采样前按会话 `uplinkRate` 计字节），超出部分丢弃后续帧并打 WARN 日志。

MQTT+UDP 会话治理：语音通道超过 **5 分钟无活动**自动回收（每 30 秒扫描一次；合法 UDP 音频包解密投递成功或收到 MQTT JSON 控制消息会刷新活动时间；回收关闭该通道语音会话、关闭 socket 通道并释放共享 `EngineSessionGuard`）。若未配置 `username`/`password`（匿名访问）且 `bindAddress` 为非回环地址，网关启动时打印 WARN 提醒配置认证或自定义 `MqttAuthenticator`。

---

## ESP32 真机对接：NVS 与外部 OTA 参数

本项目**不提供 OTA HTTP 服务端点**。官方 ESP32 固件的 MQTT 参数从 NVS 命名空间 `"mqtt"` 读取（由外部 OTA 响应写入或编译烧录时写入）。要让真机连上 Tela Fati 的 MQTT+UDP 网关，需要写入以下键：

| NVS 键（namespace `mqtt`） | 类型 | 示例值 | 说明 |
| --- | --- | --- | --- |
| `endpoint` | string | `192.168.1.100:1883` | 内嵌 MQTT Broker 的地址与端口（`host:port`） |
| `client_id` | string | `GID_default@@@11_22_33_44_55_66@@@<uuid>` | MQTT 客户端 ID；推荐保留 `@@@<mac下划线>@@@` 结构以便默认 `reply-topic` 推导出正确 `devices/p2p/<mac下划线>` |
| `username` | string | `esp32` | 与 `tela.fati.xiaozhi.mqtt.username` 一致（若未开启静态鉴权可留空串） |
| `password` | string | `change-me-please` | 与 `tela.fati.xiaozhi.mqtt.password` 一致 |
| `publish_topic` | string | `device-server` | 设备上行发布 JSON 的 topic（任意非空 topic 名即可，服务端按来源连接归属设备） |
| `keepalive` | int | `240` | 可选，MQTT 心跳秒数（缺省固件默认 240） |

如果你已有外部 OTA 服务（例如自建配置下发接口），让 OTA 返回 JSON 中包含以下 `mqtt` 对象即可让固件自动写入上述 NVS（具体外层 `server_time`/`activation` 等字段按你所用固件版本与 OTA 实现要求补齐）：

```json
{
  "mqtt": {
    "endpoint": "192.168.1.100:1883",
    "client_id": "GID_default@@@11_22_33_44_55_66@@@7b94d69a-9808-4c59-9c9b-704333b38aff",
    "username": "esp32",
    "password": "change-me-please",
    "publish_topic": "device-server",
    "subscribe_topic": "devices/p2p/11_22_33_44_55_66"
  }
}
```

> `subscribe_topic` 在部分固件版本中不被代码直接读取，下行 topic 由服务端 `reply-topic` 决定（默认恰好也是 `devices/p2p/<mac下划线>`），两者保持一致即可。

---

## 传输方式选型对比

| 维度 | WebSocket `/xiaozhi/v1/`（v1/v2/v3） | MQTT + UDP（`tela.fati.xiaozhi.mqtt`） |
| --- | --- | --- |
| 开启条件 | `tela.fati.xiaozhi.enabled=true` | `tela.fati.xiaozhi.mqtt.enabled=true`（需含 `tela-fati-mqtt` 与 `tela-fati-local`） |
| 控制信令通道 | WebSocket 文本帧 JSON | 内嵌 MQTT 3.1.1 Broker TCP（PUBLISH） |
| 音频通道与加密 | WebSocket 二进制帧（裸 TCP/可经反向代理 wss） | 独立 UDP socket，AES-128-CTR 每包 IV 加密（密钥由 hello 下发） |
| 二进制帧版本 | 支持 v1 裸帧、v2（16B 含 timestamp）、v3（4B 轻量头） | 不使用 WS 头版本；音频用 UDP 固定 16B 头（自带 `timestamp` 与 `sequence`） |
| 服务端鉴权 | `tela.fati.xiaozhi.api-key`（Bearer） | MQTT CONNECT username/password（或自定义 `MqttAuthenticator` Bean） |
| 端口 | 复用 Spring Web 端口（如 8080） | 独立 TCP 端口（默认 1883）+ 独立 UDP 端口（默认 8884） |
| 多设备 NAT 路由 | 天然按 WS 连接隔离 | 按 UDP 头 `ssrc` 精确路由到对应会话 + 记录源地址下发 |

常用落地建议：公网服务器优先用带 TLS 终止的 WebSocket；局域网或原生 MQTT+UDP 设备（特别是已按 `mqtt` NVS 配好 UDP 传输的固件）开启 MQTT+UDP 桥即可零改动接入，并共用同一套引擎与并发上限。
