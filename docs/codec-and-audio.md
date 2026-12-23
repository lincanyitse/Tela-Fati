# Java 音频编解码与处理指南（`tela-fati-codec`）

本文介绍 Java 侧 `io.github.lincanyitse.telafati.codec` 包的公开类与使用方式。底层全部经由 JNA Direct Mapping 调用自研 `tela_audio` 动态库（C ABI 细节见 [native-codec-api.md](native-codec-api.md)，加载顺序见 [build-and-packaging.md](build-and-packaging.md)）。

## 目录

- [通用约定](#通用约定)
- [Opus 编解码与丢包恢复](#opus-编解码与丢包恢复)
- [MP3 编码与流式解码](#mp3-编码与流式解码)
- [Speex 编解码](#speex-编解码)
- [重采样 AudioResampler](#重采样-audioresampler)
- [PCM 预处理 PcmPreprocessor](#pcm-预处理-pcmpreprocessor)
- [Ogg Opus 封装与解封装](#ogg-opus-封装与解封装)
- [WAV 与 PCM 工具](#wav-与-pcm-工具)
- [线程安全与生命周期](#线程安全与生命周期)

---

## 通用约定

- **PCM 格式**：Java 公开接口默认接收/返回 **16-bit 小端有符号 PCM 字节数组 `byte[] pcm16Le`**（2 字节一个采样，多声道交错）。部分方法额外提供 `short[]` 重载（如 `encodeShorts` / `processShorts`）。音频帧长度字符串单位换算：`bytes = 采样率 × 时长秒 × 声道数 × 2`。
- **资源管理**：所有持有原生句柄的类都实现 `AutoCloseable`，推荐用 `try (var enc = ...) { ... }`。`close()` 幂等。
- **异常**：native 返回非 `TA_OK` 时统一抛出 `AudioCodecException extends RuntimeException`，含 `errorCode()`（如 `-2` 参数错误）与包含 `ta_last_error` 详细文本的 message。JNA 加载或 ABI 不匹配抛 `UnsatisfiedLinkError`（由 `NativeAudio.ensureLoaded()` 抛出）。
- **Native 加载时机**：首次构造任何 native 包装类时内部自动调 `NativeAudio.ensureLoaded()`。想提前检查或打印诊断信息可调用：
  ```java
  NativeAudio.ensureLoaded();
  System.out.println(NativeAudio.libraryVersion());          // "1.0.0"
  System.out.println(NativeAudio.platformId());              // 例如 "windows-x86_64"
  System.out.println(NativeAudio.loadedPathDescription());   // 实际加载的动态库绝对路径或 java.library.path
  System.out.println(NativeAudio.isAvailable());             // boolean，不抛异常版本
  ```
  运行 JAR 时若不加 `--enable-native-access=ALL-UNNAMED`，JDK 21+ 对 FFM 会有警告，JNA 在最新 JDK 上运行时建议始终带上该参数以获得干净日志。

---

## Opus 编解码与丢包恢复

### `OpusEncoder`

构造方式（`sampleRate` 只能是 `8000 / 12000 / 16000 / 24000 / 48000`，`channels` 为 1 或 2）：

| 构造 / 工厂 | 说明 |
| --- | --- |
| `new OpusEncoder(int sampleRate, int channels, int bitrate)` | 默认帧长 20ms |
| `new OpusEncoder(int sampleRate, int channels, int bitrate, int frameDurationMs)` | 指定整毫秒帧长（如 20、40、60） |
| `OpusEncoder.builder(sampleRate, channels).bitrate(24000).frameDurationMs(60).complexity(5).vbr(true).application(OpusApplication.AUDIO).voiceSignal(true).build()` | Builder 精细配置；`frameDurationMs(double)` 支持小数如 `2.5`，`frameSamples(int)` 直接指定每声道采样数 |

`OpusApplication` 枚举：`VOIP`（默认，语音）、`AUDIO`（通用音频/音乐）、`RESTRICTED_LOWDELAY`（极低延迟受限模式，禁用 lookahead，谨慎使用）。静态工具方法 `OpusEncoder.isOpusRate(int)` 可用于在构造前快速判断某个采样率是否为 Opus 支持的五种采样率之一（8000/12000/16000/24000/48000 Hz）。

常用方法：

| 方法 | 返回值 | 说明 |
| --- | --- | --- |
| `encodeFrame(byte[] pcm16Le)` | `byte[]` | 编码**恰好一帧**的 PCM（`pcm16Le.length` 必须等于 `frameBytes()`） |
| `encodeShorts(short[] pcm)` / `encodeShortsRange(short[] pcm, int offset, int samples)` | `byte[]` | `short[]` 输入版本 |
| `frameSamples()` / `frameDurationMillis()` / `frameDurationMs()` / `frameBytes()` | int / double | 帧信息；`frameBytes() = frameSamples × channels × 2` |
| `lookahead48k()` | int | Opus lookahead 换算到 **48kHz** 时间基的采样数（Ogg `OpusHead` 的 `pre_skip` 直接用它！） |
| `lookaheadInputSamples()` | int | Opus lookahead 在**当前输入采样率**下的采样数 |
| `setBitrate(int bps)` / `bitrate()` | void / int | 运行期动态调码率 / 查询当前码率 |
| `encode(Flow.Publisher<byte[]> pcm16Frames)` | `Flow.Publisher<byte[]>` | 流式编码：上游可给任意大小的 PCM 字节块（内部 `ReframingSubscriber` 自动重切整帧并在末尾补零成整帧），输出为**一包一个元素**的 `Flow.Publisher<byte[]>` |

### `OpusDecoder`（含 PLC 与 FEC）

```java
try (OpusDecoder dec = new OpusDecoder(48000, 1)) {
    byte[] pcm1 = dec.decodePacket(opusPacket);       // 正常解码一个包 -> PCM16 小端字节数组
    byte[] lost = dec.decodePlc();                    // 丢 1 包时 PLC，默认 20ms
    byte[] lost40 = dec.decodePlc(40);                // PLC 指定时长毫秒
    byte[] fec = dec.decodeFec(nextReceivedPacket);   // 有下一包时用下一包的 FEC 信息恢复上一包
}
```

- 构造函数还有 `new OpusDecoder(sampleRate, channels, plcDurationMs)` 可自定义 `decodePlc()` 无参默认时长。
- `decodePacketToShorts` / `decodePlcToShorts` / `decodePlcToShorts(int samplesPerChannel)` 返回 `short[]`。
- `decode(Flow.Publisher<byte[]> packets)` 返回 `Flow.Publisher<byte[]>`：把上游一包一个元素的压缩包流映射为 PCM 块流。

### 纯 Java Opus 包信息解析 `OpusPacketInfo`

无需加载 native 库即可解析 Opus 包 TOC（Table of Contents）字节：

- `OpusPacketInfo.samplesPerPacket48k(byte[] packet)`：返回该 Opus 包在 **48kHz** 时间基下代表的采样帧数（用于 RTP 时间戳递增、jitter buffer 排程、精确计算时长）；
- `OpusPacketInfo.frameCount(byte[] data, int offset, int length)`：包内帧数（1 到 48）；
- `OpusPacketInfo.samplesPerFrame48k(byte[] data, int offset, int length)`：单帧 48k 采样数。

---

## MP3 编码与流式解码

### `Mp3Encoder`（libmp3lame）

```java
// 一次性编码（含 encode + flush，输出完整 MP3 码流，不含 ID3 标签）
byte[] mp3 = Mp3Encoder.encodeAll(pcm16Le, 16000, 1, 48000);

// 分段/流式编码
try (Mp3Encoder enc = Mp3Encoder.builder(16000, 1)
        .bitrate(48000)             // CBR 比特率 bps（默认按码率，范围 8..320 kbps）
        .vbr(false)                 // true 开启 VBR
        .vbrQuality(4)              // VBR q 0..9（0 最高质量）
        .outSampleRate(16000)       // LAME 输出采样率（可与输入采样率不同，LAME 内部重采样）
        .build()) {
    byte[] part1 = enc.encode(pcmChunk1);   // 任意长度 PCM 字节块（自动处理内部缓冲）
    byte[] part2 = enc.encodeShorts(shortPcm);
    byte[] tail = enc.flush();              // 必须调用一次排空尾帧！重复调用安全返回空
    byte[] id3 = enc.id3v2Header();         // 如需 ID3v2 头，手动写到 MP3 文件最前面
}
```

注意事项：
- `flush()` 之后编码器进入 EOF 状态，再调 `encode` 会抛异常。每段独立 MP3 文件使用独立的 `Mp3Encoder` 实例。
- 流式接口 `enc.encode(Flow.Publisher<byte[]> pcm16Frames)` 输出的最后一个元素包含 `flush()` 尾包（参考 `Mp3Encoder` 的 `onComplete` 实现）。
- 默认**不自动插入** ID3 标签或 Xing/VBR 信息头（C 层关闭 `write_id3tag_automatic` 和 `bWriteVbrTag`），因此解码出来的 PCM 长度与输入更线性，适合语音传输与帧流处理。

### `Mp3Decoder`（minimp3 流式解码）

`Mp3Decoder` 支持**任意字节分块**喂入（不会把半个 MP3 帧切碎丢掉，完整帧解析在 C 层完成）：

```java
try (Mp3Decoder dec = new Mp3Decoder()) {
    ByteArrayOutputStream pcmAll = new ByteArrayOutputStream();
    pcmAll.writeBytes(dec.decode(mp3BytesChunk1)); // 喂入任意长度分片，返回本次解出的全部 PCM
    pcmAll.writeBytes(dec.decode(mp3BytesChunk2));
    pcmAll.writeBytes(dec.finish());               // 结束输入，排空内部残余 PCM（幂等）
    PcmAudio whole = new PcmAudio(pcmAll.toByteArray(), dec.sampleRate(), dec.channels());
}
```

实际公开方法语义（与 `Mp3Decoder.java` 一致）：
- `decode(byte[] mp3Chunk)`：同步喂入压缩字节，内部先调 `ta_decode_stream` 再循环 `ta_read_pcm` 直至 `TA_PARAM_PCM_AVAILABLE == 0`，把**本次能解出的全部 PCM16 字节**一次性返回（可能为 0 长度，因为半帧还在内部攒着）。若已经调过 `finish()` 再调 `decode()` 会抛 `IllegalStateException`（提示先 `reset()` 或新建实例）。
- `finish()`：结束输入，循环 `ta_read_pcm` 把内部剩余已解码 PCM 排空返回（内部有循环上限保护防止死循环）。幂等；调用后把 `finished` 置 `true`，后续 `decode()` 会拒绝输入，复用同一实例需先调 `reset()`。
- `reset()`：调用 `ta_reset` 重置底层解码状态并清空 `finished` 与产出标记，用于处理下一段独立的 MP3 流。
- `hasOutput()`：注意它是 **“是否曾经产出过非空解码音频”** 的布尔标记（一旦产出过即保持 `true`），**不是**“内部还有没有剩余 PCM 没读完”——因为 `decode()` 本身已经循环排空到了 `PCM_AVAILABLE == 0`。
- `sampleRate()` / `decodedSampleRate()` / `channels()` / `decodedChannels()`：首帧解析前的构造初值 vs 首帧解析后的码流实际值（`decodedSampleRate` / `decodedChannels` 就是 `sampleRate()` / `channels()` 的别名）。`decodeAll` 在解码后读取二者填入 `PcmAudio`；`decodeAll` 在 `decode + finish` 后 PCM 仍为空且从未产出过音频时抛 `AudioCodecException`（`TA_ERR_DECODE_FAILED`）。
- 一次性解码：`Mp3Decoder.decodeAll(byte[] mp3Bytes)` 返回 `PcmAudio(byte[] pcm, int sampleRate, int channels)`。
- 流式接口：`dec.decode(Flow.Publisher<byte[]> packets)` 把压缩包流转换为 PCM 字节流。

---

## Speex 编解码

Speex 仅支持单声道（`channels == 1`），采样率三档：

| 模式 | 采样率 (Hz) | 每帧样本数（20ms） | 每帧 PCM 字节数 |
| --- | --- | --- | --- |
| NB（窄带） | 8000 | 160 | 320 |
| WB（宽带） | 16000 | 320 | 640 |
| UWB（超宽带） | 32000 | 640 | 1280 |

### `SpeexEncoder`

```java
try (SpeexEncoder enc = SpeexEncoder.builder(16000)
        .quality(8)            // CBR 质量 0..10，默认 8
        .vbr(true)             // 开启 VBR
        .vbrQuality(6)         // VBR 质量 0..10（默认 8）
        .bitrate(24000)        // 可选：ABR 目标比特率 bps（设置后优先）
        .denoise(true)         // 编码前开启 SpeexDSP 降噪（默认 false）
        .agc(false)            // 编码前 AGC（默认 false）
        .lengthHeader(false)   // true 时在编码包前加 1 字节负载长度（兼容部分 IoT 协议）
        .build()) {
    byte[] headerPacket = enc.headerPacket(); // 80 字节左右的 SpeexHeader 包（保存/发给解码端 set header）
    byte[] packet = enc.encodeFrame(pcmFrame640Bytes); // 必须恰好 frameBytes() 字节！
}
```

- `SpeexEncoder(int sampleRate)` 简单构造器默认 `quality=8` 等默认参数。
- 帧信息：`sampleRate()`、`channels()`（恒 1）、`frameSamples()`、`frameBytes()`。
- `encode(Flow.Publisher<byte[]> pcm)` 同样内部自动重切整帧。

### `SpeexDecoder`

```java
// 裸包模式（默认）：不剥离首字节
try (SpeexDecoder dec = new SpeexDecoder(16000)) {
    byte[] pcm = dec.decodePacket(speexPacket);
}
// 带长度头模式：第二个参数 lengthHeader，第三个参数 autoStripLengthHeader
try (SpeexDecoder dec = new SpeexDecoder(16000, false, true)) {
    byte[] pcm = dec.decodePacket(maybePrefixedPacket);
}
```

长度头剥离带安全检查：只有包长度大于 1 且首字节等于剩余字节数（`data[0] == size - 1`）时才剥掉首字节，所以即便混入无长度头包也不会把有效数据首字节误删（见 [native-codec-api.md](native-codec-api.md#open-前设置的创建参数经-ta_set_int-写入上下文ta_open-时生效)）。解码输出容量固定按一个 Speex 帧大小分配。

---

## 重采样 AudioResampler

`AudioResampler` 是**有状态**采样率转换器（内部维护滤波器历史状态与 `out_ready` 队列），适合处理连续 PCM 流；一次性转换也可用静态方法。

- 构造：
  - `new AudioResampler(int inRate, int outRate, int channels)`（后端 `AUTO`：有 soxr 用 soxr，否则 SpeexDSP；质量 `-1` 默认）
  - `new AudioResampler(int inRate, int outRate, int channels, ResampleBackend backend, int quality)`
- `ResampleBackend` 枚举：`AUTO`、`SOXR`（quality：`0`=QQ、`1`=LQ、`2`=MQ、`3`=HQ、`4`=VHQ，`-1`/越界默认 HQ）、`SPEEXDSP`（quality `0..10`，`-1` 默认映射为 `4`）。解析配置字符串用 `ResampleBackend.fromString(name)`（不区分大小写识别 `soxr`/`speexdsp`，`null`、`auto` 或未识别值回退为 `AUTO`）。
- 支持 `channels` 为 `1` 或 `2`（立体声原声道的采样率独立转换，不做混音！如果要转单声道请先 `Pcm16.downmixToMono` 再重采样，或按场景先后顺序处理）。

流式用法（注意必须 `flush()` 收尾）：

```java
try (AudioResampler rs = new AudioResampler(24000, 16000, 1, ResampleBackend.AUTO, -1)) {
    for (byte[] networkChunk : chunks24k) {
        byte[] out16k = rs.process(networkChunk); // 返回本次可输出的 PCM，可能为空 byte[0]（滤波器延迟中）
        consume(out16k);
    }
    byte[] tail = rs.flush(); // 排空滤波器尾部缓存（内部循环驱动 soxr flush 直至排空）
    consume(tail);
    // rs.reset(); // 若要在同一实例上开始全新的一段音频流（不保留上一段滤波器状态），调用 reset()
}
```

一次性静态方法（内部自动完成 `process` + `flush`）：
- `AudioResampler.resample(byte[] pcm16Le, int fromRate, int toRate)`：单声道便捷重载（`channels=1`）；
- `AudioResampler.resample(byte[] pcm16Le, int fromRate, int toRate, int channels)`；
- `AudioResampler.resample(byte[] pcm16Le, int fromRate, int toRate, int channels, ResampleBackend backend, int quality)`。

查询方法：`inRate()`、`outRate()`、`channels()`、`backend()`（返回解析后的实际后端，如 `AUTO` 解析为 `SOXR`）。`process` / `flush` / `reset` / `close` 均已 `synchronized` 修饰。

---

## PCM 预处理 PcmPreprocessor

基于 SpeexDSP `speex_preprocess` 的纯 PCM->PCM 信号处理：降噪（Denoise）、自动增益（AGC）、去混响（Dereverb）、语音活动标记（VAD）。

```java
try (PcmPreprocessor pre = PcmPreprocessor.builder(16000)
        .denoise(true)         // 默认即 true
        .agc(false)            // 默认 false
        .dereverb(false)       // 默认 false
        .vad(false)            // 默认 false
        .frameDurationMs(20)   // 处理帧长毫秒（默认 20ms），16k 下 320 采样/帧
        .build()) {
    byte[] out1 = pre.process(arbitraryPcmBytes); // 输入任意长度 PCM16 字节，内部攒整帧处理并排空可取输出
    byte[] out2 = pre.processShorts(shortPcm);
}
```

实际公开方法（与 `PcmPreprocessor.java` 一致）：
- `process(byte[] pcm16Le)` / `processShorts(short[] pcm)`：输入**不要求**是整帧倍数（但 `byte[]` 版本要求长度为偶数，奇数字节数直接抛 `IllegalArgumentException`），C 层 `in_fifo` 自动攒满 `frameSamples` 再逐帧跑 `speex_preprocess_run`，输出先进入 `out_fifo`；Java 侧把 `ta_process_pcm` 的输出加上随后循环 `ta_read_pcm` 读到的所有 `out_fifo` 存量一起拼接返回（因为存在最多一帧的处理延迟，**返回字节数不一定等于本次输入字节数**，请勿假设 1:1 同步返回！）。`new PcmPreprocessor(int sampleRate)` 等价于 `builder(sampleRate).build()`（默认 `denoise=true`）。
- `setDenoise(boolean on)`：运行时动态设置降噪开关（内部经 `NativeAudio.setInt` 下发 `TA_PARAM_DENOISE`，返回传入的 `on` 值）。
- `reset()`：重置底层预处理器状态（调用 `ta_reset`）。
- `frameSamples()` / `sampleRate()`：查询帧配置。
- VAD 开关参数 `vad(true)` 开启的是 SpeexDSP 内部语音活动/概率辅助门控；项目中的**切句 VAD**（产生 `SPEECH_START`/`SPEECH_END`/`SpeechSegment`）请使用 `tela-fati-vad` 的 `AdaptiveVadEngine` 或 `SherpaVadEngine`。

---

## Ogg Opus 封装与解封装

纯 Java 实现的 Ogg 容器封装与解封装（不依赖第三方 `j-ogg` 库），带完整 Ogg CRC 校验、`OpusHead` / `OpusTags` 头生成与读取：

### `OggOpusWriter`

- 流式逐包写入（推荐用于编码器边编码边落盘）：
  ```java
  try (OpusEncoder enc = new OpusEncoder(48000, 1, 32000);
       var os = java.nio.file.Files.newOutputStream(outPath);
       OggOpusWriter writer = new OggOpusWriter(os, 1, enc.lookahead48k(), 48000)) {
      for (byte[] frameChunk : pcm48kChunks) {
          writer.writePacket(enc.encodeFrame(frameChunk)); // 每次喂恰好 enc.frameBytes() 字节
      }
  } // close() 自动 flush 末尾页并写好 granule position
  ```
- 构造参数：
  - `OggOpusWriter(OutputStream out, int channels)`：默认 `preSkip48k` 自动估算（建议显式传 `enc.lookahead48k()` 以获得精确播放起始时间）；
  - `OggOpusWriter(OutputStream out, int channels, int preSkip48k)`：按 48kHz 时间基的 pre-skip（写入 `OpusHead`）；
  - `OggOpusWriter(OutputStream out, int channels, int preSkip48k, int inputSampleRate)`：第四个参数用于设置 `OpusHead` 中的 `input_sample_rate` 元数据字段（仅信息字段，Ogg granule 时间基始终为 48kHz）。
- 静态便捷方法（适合已编码好全部 packet 列表）：
  - `OggOpusWriter.write(OutputStream out, List<byte[]> packets, int channels)`
  - `OggOpusWriter.write(OutputStream out, List<byte[]> packets, int channels, int preSkip48k)`
- 实现细节：`writePacket` 写入的必须是一个**已编码好的 Opus 压缩包**（不是 PCM！），内部正确处理 lacing value（含 `255` 倍数的大包分段，修复了 `lace++` 计数问题）与每页 CRC32（多项式 `0x04C11DB7`）。

### `OggOpusReader`

- `OggOpusReader.read(byte[] ogg)` 返回 `OggOpusData`（record，含解析出的 `OpusHead` 元数据字段如声道数、原始输入采样率、`pre_skip`，以及按序提取出的全部 Opus 数据包列表；首包 `OpusHead`、第二包 `OpusTags` 与音频包分离处理，校验每页 CRC，CRC 不匹配抛异常）。
- `OggOpusReader.decodeToPcm(byte[] oggBytes, int outputSampleRate)`：一站式完成“解 Ogg 封装 -> 用自研 Opus 解码器解码全部音频包 -> 重采样到 `outputSampleRate`（同时按 `pre_skip` 去掉编码器前导延迟）”，返回 `PcmAudio`。快速把 `.opus` 文件读成 16kHz 识别用 PCM 的代码只需一行：
  ```java
  PcmAudio pcm16k = OggOpusReader.decodeToPcm(Files.readAllBytes(Path.of("a.opus")), 16000);
  ```

---

## WAV 与 PCM 工具

### `WavFile`（`core.audio`，纯 Java 无 native 依赖）

- `WavFile.write(Path path, byte[] pcm16Le, int sampleRate, int channels)`：写标准 44 字节头 PCM16 WAV。
- `WavFile.read(Path path)` / `WavFile.parse(byte[] wavBytes)`：返回 `WavFile.WavData`（含 `sampleRate()`、`channels()`、`pcm()`）。支持：
  - PCM16（format tag 1）、PCM32（转 16）、IEEE float32（format tag 3，归一化到 PCM16）；
  - `WAVEFORMATEXTENSIBLE` 兼容解析与奇数长度 RIFF chunk 后的 `0` 填充字节跳过（`LIST` 等附加 chunk 在 `data` 之前也能正确解析）。
- `WavData.monoPcm()`：把立体声/多声道混成单声道 PCM16 字节数组。

### `Pcm16` 与 `PcmFrames`（`core.audio`）

- `Pcm16.toShorts(byte[] pcm16Le)` / `Pcm16.fromShorts(short[] s)` / `Pcm16.fromShorts(short[] s, int offset, int len)`：`byte[]` 小端与 `short[]` 互转。
- `Pcm16.toFloats(byte[] pcm16Le)` / `Pcm16.fromFloats(float[] f)`：`[-1.0, 1.0]` 浮点 PCM 与 int16 互转（供 sherpa-onnx 等模型 API 使用）。
- `Pcm16.downmixToMono(byte[] pcm, int channels)`：多声道均值混音为单声道。

---

## 线程安全与生命周期

- 本模块中暴露给用户的包装类方法（`Mp3Encoder.encode`、`Mp3Decoder.decode`、`AudioResampler.process`、`PcmPreprocessor.process` 等）内部以 `synchronized` 保证单实例方法互斥；但 Opus/Speex 的部分 `encodeFrame`/`decodePacket` 为低开销考虑不做全局加锁——**同一实例不要在多个线程无外部同步地并发调用编解码**。推荐“一个流/会话一套独立的编码器、解码器实例”，正如 `XiaozhiWebSocketHandler` 的每次回答下行独立 `OpusEncoder`、每连接独立 `OpusDecoder` 做法。
- `close()` 之后再次调用编解码方法可能触发 JNA 空指针或 `IllegalStateException`，调用方应通过 `isRunning()` 或在 `try-with-resources` 作用域内使用避免。
- 把 `tela-fati-codec` 的 jar 单独拷到别的目录脱离项目运行时，`NativeAudio` 会自动从 jar 内 `/native/<platformId>/` 把当前平台的 `tela_audio` 释放到临时目录并加载（详见 [build-and-packaging.md](build-and-packaging.md#nativeaudio-五步加载顺序)）。这也要求 jar 内确实打进了对应平台库——跨平台发布见打包文档。
