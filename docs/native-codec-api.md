# C Wrapper 原生 API 参考（`tela_audio.h`）

本文是 `tela_audio` 动态库的**完整 ABI 参考**，与 [native/include/tela_audio.h](../native/include/tela_audio.h) 一一对应。Java 侧绑定镜像位于 `tela-fati-codec/src/main/java/io/github/lincanyitse/telafati/codec/nativeapi/TelaAudioLibrary.java`。

- 头文件与语言标准：**C99**（兼容 C++，`extern "C"`），仅公开 `#include <stdint.h>` 与 `void*` 不透明句柄，不暴露第三方库头文件。
- 当前 ABI 版本：`TA_ABI_VERSION = 0x00010000`（`major << 16 | minor << 8 | patch`，即 `1.0.0`）；`ta_version()` 返回 `"1.0.0"`。
- 导出符号：仅 `ta_*` 函数（当前头文件共声明 **31** 个导出函数）。
- 链接与调用约定：`void*` 句柄由库分配管理，跨平台统一标准 C 调用约定（cdecl，Windows x64 单一调用约定）。

## 目录

- [基础类型与常量枚举](#基础类型与常量枚举)
- [参数 ID 完整参考](#参数-id-完整参考)
- [错误码与错误信息](#错误码与错误信息)
- [句柄生命周期与状态规则](#句柄生命周期与状态规则)
- [全部导出函数参考](#全部导出函数参考)
- [PCM 长度与数据格式约定](#pcm-长度与数据格式约定)
- [典型调用序列示例](#典型调用序列示例)
- [ABI 兼容规则与新增编解码器指南](#abi-兼容规则与新增编解码器指南)

---

## 基础类型与常量枚举

```c
typedef void* TelaHandle;
#define TA_ABI_VERSION 0x00010000
```

导出宏 `TA_API`：Windows 构建库内部展开为 `__declspec(dllexport)`（由 `TA_BUILDING_LIBRARY` 控制），外部调用方看到 `dllimport`；Linux/macOS 展开为 `__attribute__((visibility("default")))`。

### 编解码 / 处理器类型 `codec_type`

| 宏 | 值 | 方向支持 | 底层实现 |
| --- | --- | --- | --- |
| `TA_CODEC_UNKNOWN` | 0 | 不支持 | 占位 |
| `TA_CODEC_OPUS` | 1 | encode / decode | libopus（默认采样率 48000 Hz） |
| `TA_CODEC_MP3` | 2 | encode / decode | encode: libmp3lame（默认 44100 Hz，encode 默认 2 声道，decode 默认 1 声道）；decode: minimp3 流式解码 |
| `TA_CODEC_SPEEX` | 3 | encode / decode | Speex NB(8k)/WB(16k)/UWB(32k)，仅单声道（默认 16000 Hz） |
| `TA_CODEC_WAV` | 4 | encode / decode | PCM16 直通（`encode` 原样返回输入字节，`decode` 原样返回 PCM） |
| `TA_CODEC_PREPROCESS` | 5 | **无方向限制（PCM->PCM 处理）** | SpeexDSP 预处理：降噪 / AGC / 去混响 / VAD（默认 16000 Hz，`denoise` 默认 1） |

### 方向 `direction`

| 宏 | 值 | 说明 |
| --- | --- | --- |
| `TA_DIR_ENCODE` | 1 | PCM -> 编码包 |
| `TA_DIR_DECODE` | 2 | 编码包 -> PCM |

### 重采样后端 `backend`

| 宏 | 值 | 说明 |
| --- | --- | --- |
| `TA_RESAMPLE_AUTO` | 0 | 编译含 libsoxr 时选 `SOXR`，否则选 `SPEEXDSP` |
| `TA_RESAMPLE_SOXR` | 1 | libsoxr（若未编译进库，`ta_resampler_create` 返回 `TA_ERR_NOT_SUPPORTED`） |
| `TA_RESAMPLE_SPEEXDSP` | 2 | SpeexDSP resampler（同上，未编译时返回 `TA_ERR_NOT_SUPPORTED`） |

---

## 参数 ID 完整参考

参数通过 `ta_set_int` / `ta_get_int` 读写整数参数，通过 `ta_set_data` / `ta_get_data` 读写二进制数据参数（目前仅 `TA_PARAM_HEADER_DATA` 读取）。

### `open` 前设置的创建参数（经 `ta_set_int` 写入上下文，`ta_open` 时生效）

| 宏名 | 值 | 适用对象 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `TA_PARAM_SAMPLE_RATE` | 1001 | 编解码器 / PREPROCESS | OPUS 48000、MP3 44100、SPEEX 16000、WAV 16000、PREPROCESS 16000 | 采样率 Hz。Opus 支持 8000/12000/16000/24000/48000；Speex 按值自动选 NB(8000)/WB(16000)/UWB(32000)（非 8k/32k 的正采样率按 WB 处理或根据 libspeex 模式，Java `SpeexEncoder` 限定 8000/16000/32000） |
| `TA_PARAM_CHANNELS` | 1002 | 编解码器 / PREPROCESS | OPUS 1、MP3 enc 2 / dec 1、其余 1 | 声道数；Speex 仅单声道（1）；`PREPROCESS` 按单声道处理 |
| `TA_PARAM_BITRATE` | 1003 | OPUS / SPEEX / MP3 enc | 0（Opus 由 libopus 默认决定；MP3 默认 128 kbps） | 比特率 bps。MP3 CBR 时按 bps 换算 kbps 并夹取在 8..320；Speex 作为 ABR 目标比特率（>0 时设置 `SPEEX_SET_ABR`） |
| `TA_PARAM_OUT_SAMPLE_RATE` | 1004 | MP3 enc | 0（表示与输入 `sample_rate` 相同） | LAME 输出采样率：内部调用 `lame_set_in_samplerate(输入)` + `lame_set_out_samplerate(out_rate)`，由 LAME 完成输入到输出采样率的重采样 |
| `TA_PARAM_FRAME_DURATION_MS` | 2001 | OPUS | 20（`ta_api.c` 上下文默认；Open 前设置） | Opus 帧长毫秒整数；调用 `ta_set_int` 设置此项会把 `frame_size_samples` 清零，改为按毫秒计算帧样本数 |
| `TA_PARAM_FRAME_SIZE_SAMPLES` | 2002 | OPUS / SPEEX | 0（未显式指定则由编码器/毫秒值决定） | 每声道每帧采样数；`>0` 时优先按指定样本数作为帧长（支持 2.5ms = 120 samples@48k 等小数毫秒帧长），因此与 `FRAME_DURATION_MS` 的设置顺序遵循后设置者生效 |
| `TA_PARAM_VBR_QUALITY` | 3001 | SPEEX / MP3 enc | -1（MP3 VBR 时取 4） | Speex VBR 质量 0..10；MP3 LAME VBR q（0 最好，9 最差，0..9 内夹取） |
| `TA_PARAM_COMPLEXITY` | 3002 | OPUS | -1（libopus 默认） | Opus 编码复杂度 0..10 |
| `TA_PARAM_VBR` | 3003 | OPUS / SPEEX / MP3 enc | -1（Opus/Speex 保持库默认；MP3 非 1 即 CBR） | 可变比特率开关：0 关(CBR)、1 开(VBR)、-1 默认 |
| `TA_PARAM_DENOISE` | 3004 | SPEEX enc / PREPROCESS | SPEEX 0 / PREPROCESS 1 | 降噪开关 0/1（Speex 编码内部联动 SpeexDSP preprocess；PREPROCESS 的降噪） |
| `TA_PARAM_AGC` | 3005 | SPEEX enc / PREPROCESS | 0 | 自动增益控制 0/1 |
| `TA_PARAM_DEREVERB` | 3006 | PREPROCESS | 0 | 去混响 0/1 |
| `TA_PARAM_VAD` | 3007 | SPEEX enc / PREPROCESS | 0 | 预处理 VAD 开关 0/1（在 `get_int` 中另有读取语义，见下表） |
| `TA_PARAM_QUALITY` | 3008 | SPEEX | 8（上下文默认质量） | Speex CBR 质量等级 0..10（未开 VBR 时设置 `SPEEX_SET_QUALITY`） |
| `TA_PARAM_APPLICATION` | 4001 | OPUS | 0 | Opus application：0 = VOIP（`OPUS_APPLICATION_VOIP`）、1 = AUDIO（`OPUS_APPLICATION_AUDIO`）、2 = RESTRICTED_LOWDELAY |
| `TA_PARAM_OPUS_SIGNAL` | 4002 | OPUS | 0 | 信号类型提示：0 = AUTO、1 = VOICE、2 = MUSIC（映射到 `OPUS_SET_SIGNAL`） |
| `TA_PARAM_STRIP_LENGTH_HEADER` | 4004 | SPEEX dec | 0（不剥离） | 解码长度头处理：`0` 不剥离（裸包输入）；非 `0`（`1` 或 `-1`）时启用长度头剥离，**带一致性守卫**——仅当 `size > 1` 且 `data[0] == (uint8_t)(size - 1)` 时才跳过首字节，避免误吞正常 Speex 包首字节 |
| `TA_PARAM_ADD_LENGTH_HEADER` | 4005 | SPEEX enc | 0（裸包） | 编码时是否在包前加 1 字节负载长度：0 不加、1 加（与 `audio-codec-api` / 部分固件对齐） |

> 注：上表中除注明默认值不同项外，`ta_set_int` 在 `ta_api.c` 只做基础存储，`ta_open` 时各 codec 的 `open` 钩子才实际下发到 libopus/libmp3lame/Speex 实例。要在 `open` 前完成参数配置。

### 运行期动态可调参数（`ta_open` 之后调用 `ta_set_int`）

| 参数 ID | 支持对象 | 行为 |
| --- | --- | --- |
| `TA_PARAM_BITRATE` | OPUS | `opus_encoder_ctl(..., OPUS_SET_BITRATE, value)`（value > 0） |
| `TA_PARAM_COMPLEXITY` | OPUS | `OPUS_SET_COMPLEXITY`（0..10） |
| `TA_PARAM_VBR` | OPUS | `OPUS_SET_VBR`（0 或 1） |
| `TA_PARAM_QUALITY` | SPEEX enc | 立即更新 `SPEEX_SET_QUALITY`（0..10） |
| `TA_PARAM_VBR` | SPEEX enc | 立即更新 `SPEEX_SET_VBR`（0 或 1） |
| `TA_PARAM_DENOISE` / `TA_PARAM_AGC` / `TA_PARAM_VAD` | SPEEX enc / PREPROCESS | 立即重配内部 SpeexDSP preprocess 实例（PREPROCESS 支持全部四个开关含 `DEREVERB`） |

### 仅 `ta_get_int` 读取的状态 / 派生参数

| 宏名 | 值 | 返回含义 |
| --- | --- | --- |
| `TA_PARAM_FRAME_SIZE_SAMPLES` | 2002 | `open` 后每声道每帧采样数：Opus 为配置的帧长样本数；Speex 由 `SPEEX_GET_FRAME_SIZE` 得到（NB 160 / WB 320 / UWB 640，20ms）；MP3 enc 为 1152（MPEG1）或 576（MPEG2/2.5） |
| `TA_PARAM_FRAME_BYTES` | 2003 | `frame_size_samples * channels * 2`（每帧对应的 PCM16 字节数） |
| `TA_PARAM_LOOKAHEAD` | 2004 | Opus 编码器 lookahead（**以输入采样率为单位**的采样数，`OPUS_GET_LOOKAHEAD`；Ogg 封装 `OpusHead` 的 `pre_skip` 需 48k 时间基，可参考 Java `OpusEncoder.lookahead48k()` 换算） |
| `TA_PARAM_VAD` | 3007 | `PREPROCESS` 类型在 `get_int` 时返回**最近一次处理帧的 VAD 判定结果**（`last_vad`，非 0 表示语音） |
| `TA_PARAM_PCM_AVAILABLE` | 5001 | 内部 PCM 输出 FIFO 当前可读 int16 **采样值个数**：MP3 流式解码器返回解码缓冲中剩余采样数；PREPROCESS 返回处理后待读采样数；其它类型返回 0 |
| `TA_PARAM_PCM_PENDING` | 5002 | 流编码器内部缓存输入采样数（当前各实现返回 0，预留接口） |
| `TA_PARAM_SAMPLE_RATE` / `TA_PARAM_CHANNELS` | 1001 / 1002 | MP3 解码器在读到首个完整帧后返回**码流实际采样率与声道数**，未读到前返回 `open` 前设置的值；其它类型返回上下文配置值 |
| `TA_PARAM_BITRATE` | 1003 | Opus 编码返回 `OPUS_GET_BITRATE` 实际比特率；MP3 编码 `open` 后为 LAME 实际比特率（bps） |
| `TA_PARAM_OUT_SAMPLE_RATE` | 1004 | 返回 MP3 输出采样率（未设置 `out_sample_rate` 时回退为 `sample_rate`） |

### 二进制参数（`ta_set_data` / `ta_get_data`）

| 宏名 | 值 | 函数 | 说明 |
| --- | --- | --- | --- |
| `TA_PARAM_HEADER_DATA` | 4003 | `ta_get_data`（MP3 enc / SPEEX） | MP3 编码：返回 LAME `id3v2` 标签字节（调用 `id3tag_init` + `id3tag_add_v2`，**不含编码音频**，适合手动写到文件头）；Speex：返回标准 `SpeexHeader` 序列化包（`speex_header_to_packet`，含 `Speex ` 魔数与模式信息，常用于 Ogg Speex 首包） |
| `TA_PARAM_HEADER_DATA` | 4003 | `ta_set_data`（SPEEX dec） | 向 Speex 解码器提供头部包（`speex_decoder_ctl` 的 `SPEEX_SET_HEADER`），使后续裸帧解码器携带正确的流参数信息 |

`ta_get_data` 支持**两段式长度探测**：先传 `data = NULL`（`*size` 入参为缓冲容量提示或 0）调用一次，返回 `TA_OK` 且 `*size` 写入所需字节数；再分配恰好大小的 `uint8_t[]` 二次调用拷出数据。若 `data != NULL` 但容量不足，返回 `TA_ERR_BUFFER_TOO_SMALL` 并通过 `*size` 告知所需字节数。

---

## 错误码与错误信息

| 宏名 | 数值 | `ta_error_string(code)` 文本 |
| --- | --- | --- |
| `TA_OK` | 0 | `"success"` |
| `TA_ERR_UNKNOWN` | -1 | `"unknown error"` |
| `TA_ERR_INVALID_PARAM` | -2 | `"invalid parameter"` |
| `TA_ERR_INVALID_HANDLE` | -3 | `"invalid or closed handle"` |
| `TA_ERR_INIT_FAILED` | -4 | `"codec initialization failed"` |
| `TA_ERR_ENCODE_FAILED` | -5 | `"encode failed"` |
| `TA_ERR_DECODE_FAILED` | -6 | `"decode failed"` |
| `TA_ERR_BUFFER_TOO_SMALL` | -7 | `"output buffer too small"` |
| `TA_ERR_NOT_SUPPORTED` | -8 | `"feature not compiled or supported by codec"` |
| `TA_ERR_BAD_STATE` | -9 | `"invalid handle state"` |
| `TA_ERR_OUT_OF_MEMORY` | -10 | `"out of memory"` |

错误信息约定：

- 所有 `ta_*` 返回值均为 `int`：`0` (`TA_OK`) 表示成功；负数错误码表示失败。
- 失败详情字符串通过 `ta_last_error(handle)`（重采样器专用 `ta_resampler_last_error(handle)`）获取——字符串存放在句柄内部缓冲区（句柄内无具体错误串时为 `NULL`），由同一句柄后续操作覆盖，调用方不要 `free()`，应在下一次调用前拷贝或读取使用。
- `ta_error_string(error_code)` 返回静态只读英文短描述字符串，始终非 `NULL`（未知码返回 `"unknown error"`）。
- 无句柄场景的错误（如 `ta_create` 参数非法、`ta_wav_header` 参数错误）直接返回负错误码，`handle` 为 `NULL` 时 `ta_last_error(NULL)` 返回 `"invalid handle"`。

---

## 句柄生命周期与状态规则

1. `ta_create(codec_type, direction, &handle)`：分配 `TaContext` 并初始化默认参数；校验 `direction` 为 1 或 2、`codec_type` 已编译支持（不支持返回 `TA_ERR_NOT_SUPPORTED` 或 `TA_ERR_INVALID_PARAM`，句柄类型已知但未编译对应功能时返回 `TA_ERR_NOT_SUPPORTED`）。此时 `is_open == 0`。
2. 配置阶段：可多次 `ta_set_int` / `ta_set_data` 覆盖默认参数。
3. `ta_open(handle)`：调用对应 codec 初始化钩子（创建 `OpusEncoder`/`OpusDecoder`、`lame_init`/`lame_init_params`、Speex 状态 + preprocess、MP3 解码缓冲、SpeexDSP 预处理状态等），成功后 `is_open = 1`。`ta_open` 必须在编解码调用前执行；重复对已打开句柄调 `ta_open` 会返回 `TA_ERR_BAD_STATE`（如需重来请先 `ta_reset` 或销毁重建）。
4. 运行阶段：按句柄方向调用对应接口（见下表）。`ta_reset(handle)` 清空内部缓冲并重置解码器/编码器状态（Opus 调用 `OPUS_RESET_STATE`；重采样器用独立的 `ta_resampler_reset`）。**MP3 编码器 `ta_flush_encoder` 后为 EOF 状态（`flushed=1`），再调 `ta_encode_stream` 返回 `TA_ERR_BAD_STATE`**；`ta_flush_encoder` 重复调用幂等（第二次起返回 `out_bytes=0, TA_OK`）。
5. `ta_destroy(handle)`：释放内部第三方状态、FIFO 与句柄结构。传入 `NULL` 或已失效句柄安全忽略（返回 `TA_ERR_INVALID_HANDLE` 或安全返回，调用方销毁后应将指针置 `NULL`，不得再使用）。

不同接口的句柄状态要求：

| 函数 | 要求句柄状态 |
| --- | --- |
| `ta_encode_packet` / `ta_decode_packet` | `is_open` 且方向分别为 encode / decode，且为包模式编解码器（Opus/Speex/WAV） |
| `ta_decode_fec` | `is_open`、`TA_DIR_DECODE` 且为 Opus 解码句柄 |
| `ta_encode_stream` / `ta_flush_encoder` | `is_open`、`TA_DIR_ENCODE` 且为 MP3 流式编码器 |
| `ta_decode_stream` / `ta_read_pcm` | `is_open`、`TA_DIR_DECODE` 且为 MP3 流式解码器（支持 `ta_read_pcm` 排空） |
| `ta_process_pcm` | `is_open`（`TA_CODEC_PREPROCESS`） |
| `ta_resampler_process` / `ta_resampler_flush` / `ta_resampler_reset` | 由 `ta_resampler_create` 创建的有效重采样句柄 |

---

## 全部导出函数参考

### 1. 元数据与能力探测（5 个）

| 函数原型 | 说明 |
| --- | --- |
| `int ta_abi_version(void)` | 返回编译进库的 `TA_ABI_VERSION`（`0x00010000`）。`NativeAudio` 加载后首先核对此值 |
| `const char* ta_version(void)` | 返回语义版本字符串 `"1.0.0"` |
| `int ta_has_codec(int codec_type, int direction)` | 查询指定编解码器及方向是否编译可用：返回 `1` 可用、`0` 不可用。OPUS/WAV/PREPROCESS 恒可用；MP3 decode（minimp3）恒可用，MP3 encode 取决于 `TA_WITH_LAME`；SPEEX 取决于 `TA_WITH_SPEEX` |
| `int ta_has_resample_backend(int backend)` | 查询 `TA_RESAMPLE_SOXR` / `TA_RESAMPLE_SPEEXDSP` 后端是否编译可用（返回 1/0） |
| `const char* ta_error_string(int error_code)` | 返回错误码静态英文描述 |

### 2. 句柄生命周期与通用参数（9 个）

| 函数原型 | 说明 |
| --- | --- |
| `int ta_create(int codec_type, int direction, TelaHandle* out_handle)` | 创建句柄，`*out_handle` 输出地址。`out_handle` 为 `NULL` 返回 `TA_ERR_INVALID_PARAM` |
| `int ta_set_int(TelaHandle handle, int param_id, int value)` | 设置整数参数（见参数表） |
| `int ta_get_int(TelaHandle handle, int param_id, int* value)` | 读取整数/派生/状态参数，`value` 不可为 `NULL` |
| `int ta_set_data(TelaHandle handle, int param_id, const uint8_t* data, int size)` | 设置二进制参数（目前支持 SPEEX dec 的 `TA_PARAM_HEADER_DATA`） |
| `int ta_get_data(TelaHandle handle, int param_id, uint8_t* data, int* size)` | 读取二进制数据（MP3 ID3v2 tag / SpeexHeader），支持 `data=NULL` 探测长度 |
| `int ta_open(TelaHandle handle)` | 初始化底层编解码实例，进入可运行状态 |
| `int ta_reset(TelaHandle handle)` | 重置句柄内部状态与缓冲（无需重新 `open`） |
| `int ta_destroy(TelaHandle handle)` | 销毁句柄并释放原生内存 |
| `const char* ta_last_error(TelaHandle handle)` | 获取最近一次失败的详细错误字符串 |

**数量核对**：元数据 5 + 生命周期与参数 9 + 包模式 3 + MP3 流编码 3 + MP3 流解码 2 + PCM 预处理 1 + 重采样 6 + WAV/封装 2 = **31 个导出函数**，与 `tela_audio.h` 中的 `TA_API` 声明数完全一致。

### 3. 包模式编解码：Opus / Speex / WAV（3 个）

```c
int ta_encode_packet(TelaHandle handle, const int16_t* pcm, int in_samples,
                     uint8_t* out, int out_capacity, int* out_bytes);
int ta_decode_packet(TelaHandle handle, const uint8_t* data, int size,
                     int16_t* out_pcm, int out_capacity, int* out_samples);
int ta_decode_fec(TelaHandle handle, const uint8_t* data, int size,
                  int16_t* out_pcm, int out_capacity, int* out_samples);
```

- `ta_encode_packet`：编码**一帧** PCM（`in_samples` = 帧长每声道样本数 × 声道数）。`out` 容量建议先用 `opus_encoder_get_size` 或留 4000+ 字节余量（Java 包装类自动处理）。Opus 要求帧长合法；Speex 输入必须等于 `frame_size_samples * channels`（不足请先补零或切片）。
- `ta_decode_packet`：解码一个压缩包。**特殊用法（Opus PLC 丢包隐藏）**：当 `data == NULL && size == 0` 时执行 PLC，填充每声道 `out_capacity / 2 / channels` 对应的采样数（受包能力上限约束）；`out_capacity` 单位是采样值个数，如双声道 20ms @48k 想填 960 样本/声道，传 `out_capacity = 1920`。
- `ta_decode_fec`：使用**下一包**携带的前向纠错信息恢复丢失包（`OPUS_SET_DECODE_FEC=1`）。仅 Opus 支持，Speex 等其它编码器返回 `TA_ERR_NOT_SUPPORTED`。

### 4. MP3 流式编码与解码（5 个）

```c
int ta_encode_bound(TelaHandle handle, int in_samples);
int ta_encode_stream(TelaHandle handle, const int16_t* pcm, int in_samples,
                     uint8_t* out, int out_capacity, int* out_bytes);
int ta_flush_encoder(TelaHandle handle, uint8_t* out, int out_capacity, int* out_bytes);

int ta_decode_stream(TelaHandle handle, const uint8_t* data, int size,
                     int16_t* out_pcm, int out_capacity, int* out_samples);
int ta_read_pcm(TelaHandle handle, int16_t* out_pcm, int out_capacity, int* out_samples);
```

- `ta_encode_bound`：返回安全编码 `in_samples`（采样值总数）所需的输出缓冲字节上界（含 LAME 内部重采样膨胀余量）。调用方分配至少该大小的 `uint8_t[]` 即可保证一次输出不返回 `TA_ERR_BUFFER_TOO_SMALL`。
- `ta_encode_stream`：可接收**任意块大小**的 PCM 输入（内部 LAME 自己缓存凑满颗粒组），不强制按 1152 对齐，但 `in_samples` 必须是 `channels` 的整数倍。单声道内部走 `lame_encode_buffer(gfp, pcm, NULL, per_ch, ...)`，双声道走 `lame_encode_buffer_interleaved`。
- `ta_flush_encoder`：排空 LAME 内部延迟样本，返回尾包字节数（可能为 0）。调用后编码器进入 EOF，不可继续 `ta_encode_stream`。
- `ta_decode_stream`：喂入**任意字节长度**的 MP3 流分片（包括几十字节的小片、跨帧切割或带 ID3/脏数据前缀的流）。内部自研 `l3_frame_bytes()` 解析 MPEG 帧头长度，只在凑齐完整帧时才调用 minimp3 解码，剩余半帧和多余压缩字节留在 `TaByteFifo` 中，绝不丢帧。解出的 PCM 推入内部 PCM FIFO，并从 `out_pcm` 弹出最多 `out_capacity` 个采样（实际产出数写 `*out_samples`）。
- `ta_read_pcm`：不喂新数据，仅从内部 PCM FIFO 继续弹出最多 `out_capacity` 个采样。当 `TA_PARAM_PCM_AVAILABLE` 显示还有余量但本次调用给的 `out_pcm` 较小、或 `decode_stream` 末尾想分段取完时使用。也可在结束输入后检查解码器残余并重复读取至无数据。

### 5. PCM 预处理（1 个）

```c
int ta_process_pcm(TelaHandle handle, const int16_t* in_pcm, int in_samples,
                   int16_t* out_pcm, int out_capacity, int* out_samples);
```

用于 `TA_CODEC_PREPROCESS` 句柄。输入**不要求整帧对齐**（可任意切片长度）：内部 `in_fifo` 先攒够 `frame_size_samples`（默认 20ms，如 16k 下 320 样本）再逐帧跑 `speex_preprocess_run`，处理完的完整帧放进 `out_fifo`，每次调用从 `out_fifo` 弹出最多 `out_capacity` 个采样写入 `out_pcm`。余留在 `out_fifo` 里的数据通过 `ta_read_pcm` 继续取走（见第 4 节），或查 `TA_PARAM_PCM_AVAILABLE` 得知存量。处理后最近一次 `TA_PARAM_VAD` 可通过 `ta_get_int` 读到。

### 6. 重采样器（6 个）

```c
int ta_resampler_create(int in_rate, int out_rate, int channels,
                        int backend, int quality, TelaHandle* out_handle);
int ta_resampler_process(TelaHandle handle, const int16_t* in_pcm, int in_samples,
                         int16_t* out_pcm, int out_capacity, int* out_samples);
int ta_resampler_flush(TelaHandle handle, int16_t* out_pcm, int out_capacity, int* out_samples);
int ta_resampler_reset(TelaHandle handle);
int ta_resampler_destroy(TelaHandle handle);
const char* ta_resampler_last_error(TelaHandle handle);
```

- `ta_resampler_create`：
  - `in_rate > 0`、`out_rate > 0`；
  - `channels` **仅支持 `1` 或 `2`**（其它返回 `TA_ERR_INVALID_PARAM`）；
  - `backend` 为 `TA_RESAMPLE_*`，未编译的后端返回 `TA_ERR_NOT_SUPPORTED`；
  - `quality` 含义按后端区分：
    - **libsoxr**：`0`=QQ、`1`=LQ、`2`=MQ、`3`=HQ、`4`=VHQ，其它值（包括 `-1` 默认）均为 HQ。固定使用 `SOXR_INT16_I` 输入输出格式、`SOXR_NO_DITHER`（关闭抖动，避免测试不可重复）和单线程 `soxr_runtime_spec(1)`；
    - **SpeexDSP**：`0..10` 为 Speex 质量（默认不传/越界 `-1` 时取 `4`）。
- `ta_resampler_process`：把 `in_samples` 个输入采样全部送入底层重采样器，产出的采样进入内部 `out_ready` FIFO，再从 FIFO 弹出**最多 `out_capacity` 个**写入 `out_pcm`，实际数量写 `*out_samples`。传入 `in_pcm=NULL` 或 `in_samples==0` 表示不喂新输入、仅排空当前 `out_ready` 已有输出（非 EOF 尾部）。
- `ta_resampler_flush`：处理流结束时调用，排空 libsoxr 滤波器延迟尾部（内部循环以 `NULL` 输入驱动 `soxr_process` 直到本次无新增 `odone`），再弹出最多 `out_capacity` 个采样；如果一次没取完，重复调用 `ta_resampler_flush` 会继续把剩余尾部取完（FIFO 已空且底层无新产出时 `*out_samples = 0`）。
- `ta_resampler_reset`：清空内部 FIFO 并复位重采样器内部状态（`soxr_clear` 或 `speex_resampler_reset_mem`），之后可处理新的一段独立音频流。
- `ta_resampler_destroy`：销毁重采样句柄。`ta_resampler_last_error` 返回句柄内错误字符串。

### 7. WAV 与封装辅助（2 个）

```c
int ta_wav_header(int sample_rate, int channels, int data_bytes, uint8_t* out, int out_capacity);
int ta_encapsulate(int codec_type, int sample_rate, int channels,
                   const uint8_t* in_data, int in_size,
                   uint8_t* out_buffer, int out_capacity, int* out_size);
```

- `ta_wav_header`：生成 44 字节标准 PCM16 RIFF/WAVE 头（`fmt ` 大小 16、audio format = 1）。成功返回 `TA_OK`（注意：不是返回长度 44）。`data_bytes` 为纯 PCM 数据字节数（不含 44 字节头）。
- `ta_encapsulate`：把裸数据直接封装为带容器头的完整文件缓冲。当前 `codec_type` **仅支持 `TA_CODEC_WAV`**（输出 = 44 字节 WAV 头 + `in_data` 原样拼接；容量不足返回 `TA_ERR_BUFFER_TOO_SMALL` 并在 `*out_size` 写入所需总字节数）；其他 `codec_type` 返回 `TA_ERR_INVALID_PARAM`。**Ogg Opus 封装不在 C 层做**，请使用 Java 侧自研的 `io.github.lincanyitse.telafati.codec.OggOpusWriter`（见 [codec-and-audio.md](codec-and-audio.md#ogg-opus-封装与解封装)）。

---

## PCM 长度与数据格式约定

这是使用本 API 最容易出错的一条规则，**头文件与所有实现共同遵守**：

1. PCM 格式为 **signed 16-bit little-endian（int16）**，无符号字节需按有符号 short 解释；多声道为**交错排列**（L R L R ...）。
2. 所有 PCM 指针参数对应的计数单位都是 **int16 采样值个数（`sample values`）**，即：`采样值个数 = 帧数(frames per channel) × 声道数`。
   - 例如单声道 20ms @16kHz：`320` 个采样，传 `in_samples = 320`，字节数组长度为 `640` 字节。
   - 例如立体声 20ms @48kHz：`960` 帧 × 2 声道 = `1920` 个采样，传 `in_samples = 1920`，字节数 `3840`。
   - `out_capacity` 同样指 **int16 采样值个数**，不是 `out_pcm` 的字节容量（JNA 中 `short[]` 长度即采样值个数）。
3. 压缩包、编码字节流、ID3/SpeexHeader 参数（`data`/`size`、`out`/`out_bytes`、`in_size`/`out_size`）的计数单位是**字节**。
4. 输入采样个数必须是 `channels` 的整数倍（如立体声输入奇数个采样值会被拒绝并返回 `TA_ERR_INVALID_PARAM`）。

---

## 典型调用序列示例

### Opus 编码 + PLC 解码（C）

```c
TelaHandle enc = NULL, dec = NULL;
ta_create(TA_CODEC_OPUS, TA_DIR_ENCODE, &enc);
ta_set_int(enc, TA_PARAM_SAMPLE_RATE, 48000);
ta_set_int(enc, TA_PARAM_CHANNELS, 1);
ta_set_int(enc, TA_PARAM_BITRATE, 32000);
ta_set_int(enc, TA_PARAM_FRAME_DURATION_MS, 20); /* 960 samples/ch */
ta_open(enc);

ta_create(TA_CODEC_OPUS, TA_DIR_DECODE, &dec);
ta_set_int(dec, TA_PARAM_SAMPLE_RATE, 48000);
ta_set_int(dec, TA_PARAM_CHANNELS, 1);
ta_open(dec);

int16_t pcm[960] = {0};       /* 填充实际 PCM */
uint8_t pkt[4000];
int pkt_bytes = 0;
ta_encode_packet(enc, pcm, 960, pkt, (int)sizeof(pkt), &pkt_bytes);

int16_t decoded[960];
int out_samples = 0;
ta_decode_packet(dec, pkt, pkt_bytes, decoded, 960, &out_samples);

/* 模拟丢包 PLC：data=NULL, size=0 */
ta_decode_packet(dec, NULL, 0, decoded, 960, &out_samples);

ta_destroy(enc);
ta_destroy(dec);
```

### 流式 MP3 解码（任意分片 + 排空 FIFO）

```c
TelaHandle dec = NULL;
ta_create(TA_CODEC_MP3, TA_DIR_DECODE, &dec);
ta_set_int(dec, TA_PARAM_SAMPLE_RATE, 16000); /* 初值，读到首帧后自动被码流真实值覆盖 */
ta_set_int(dec, TA_PARAM_CHANNELS, 1);
ta_open(dec);

int16_t pcm_out[4096];
/* 伪代码：每次从网络/文件读到 len 字节（可小至 32 字节） */
for_each_mp3_chunk(chunk, len) {
    int produced = 0;
    ta_decode_stream(dec, chunk, (int)len, pcm_out, 4096, &produced);
    consume_pcm(pcm_out, produced);

    int avail = 0;
    ta_get_int(dec, TA_PARAM_PCM_AVAILABLE, &avail);
    while (avail > 0) {
        produced = 0;
        ta_read_pcm(dec, pcm_out, 4096, &produced);
        if (produced <= 0) break;
        consume_pcm(pcm_out, produced);
        ta_get_int(dec, TA_PARAM_PCM_AVAILABLE, &avail);
    }
}
int actual_hz = 0, actual_ch = 0;
ta_get_int(dec, TA_PARAM_SAMPLE_RATE, &actual_hz);   /* 首帧解析后的真实采样率 */
ta_get_int(dec, TA_PARAM_CHANNELS, &actual_ch);
ta_destroy(dec);
```

### libsoxr 重采样（16k -> 48k，尾部 flush）

```c
TelaHandle rs = NULL;
ta_resampler_create(16000, 48000, 1, TA_RESAMPLE_AUTO, -1, &rs);
/* quality=-1 -> soxr 默认 HQ */
int16_t in[320] = {0}, out[4096];
for (int i = 0; i < 100; i++) {
    int n = 0;
    ta_resampler_process(rs, in, 320, out, 4096, &n);
    consume_pcm(out, n);
}
for (;;) {
    int n = 0;
    ta_resampler_flush(rs, out, 4096, &n);
    consume_pcm(out, n);
    if (n == 0) break;
}
ta_resampler_destroy(rs);
```

---

## ABI 兼容规则与新增编解码器指南

### ABI 版本递增规则

- **向后兼容变更（minor/patch 递增）**：新增导出 `ta_*` 函数、新增未占用的 `TA_PARAM_*` ID（只要老客户端不传就不改变既有行为）、修复内部 bug 且不改参数含义。`TA_ABI_VERSION` 是 32 位整数（`0xMMmmpp00` 结构按 `major<<16 | minor<<8 | patch` 编码）。
- **不兼容变更（major 递增）**：修改已有函数参数类型/顺序/返回值语义、改变已有 `TA_PARAM_*` ID 数值或单位、改变默认句柄行为导致旧调用出错。必须同时改：
  1. `native/include/tela_audio.h` 的 `TA_ABI_VERSION`；
  2. `TelaAudioLibrary.java` 的 `ABI_VERSION`（十六进制 int）与 `ABI_VERSION_HEX`（对应字符串，决定 JAR 解压缓存目录 `${java.io.tmpdir}/tela-audio-native/<ABI_VERSION_HEX>/...`，递增后旧 JVM 不会误用磁盘上缓存的旧 DLL！）；
  3. 本文档与 [CHANGELOG.md](../CHANGELOG.md)。

`NativeAudio.ensureLoaded()` 在 `Native.register` 之后第一件事就是比较 `ta_abi_version()` 与 `TelaAudioLibrary.ABI_VERSION`，不相等直接抛 `UnsatisfiedLinkError` 并提示重新构建 native，避免静默错位调用导致 JVM 崩溃。

### 在 C wrapper 中新增一个编解码器的步骤

以新增假想编解码器 `TA_CODEC_XXX` 为例（生产新增请先阅读 [CONTRIBUTING.md](../CONTRIBUTING.md)）：

1. **头文件枚举与声明**（`native/include/tela_audio.h`）：
   - 在 `codec_type` 宏区新增 `#define TA_CODEC_XXX 6`（保持 `UNKNOWN=0` 不动）；
   - 如需新增参数 ID，选未占用号段（1000 通用基础、2000 帧长、3000 质量/预处理、4000 私有特性、5000 状态只读），不要复用已有数值；
   - 如需导出专属函数，命名 `ta_xxx_*` 并加 `TA_API`（CMake 会自动把它加入导出文件）。非 `ta_` 前缀符号默认隐藏。
2. **内部上下文与注册**（`native/src/ta_internal.h` 与 `native/src/ta_api.c`）：
   - 在 `ta_default_params`（`ta_api.c` 顶部 `ctx` 默认参数 switch）设置合理默认采样率/声道/码率；
   - 在 `ta_has_codec(codec_type, direction)` 增加对应分支（结合 `#ifdef TA_WITH_XXX`）；
   - 在 `ta_create` 的类型分发表中接入你的 `create_xxx_context(TaContext*)` 构造函数；
   - 在 `TaContext` 内部虚表（`encode_packet`/`decode_packet`/`encode_stream`/`decode_stream`/`read_pcm`/`process_pcm` 等函数指针）填充实现钩子；不支持的功能保持 `NULL`（`ta_api.c` 会自动返回 `TA_ERR_BAD_STATE` 或 `TA_ERR_NOT_SUPPORTED`）。
3. **实现文件**（如 `native/src/codecs/ta_xxx.c`）：
   - 遵循“所有 PCM 计数是采样值个数”“错误经 `ta_fail(ctx, code, ...)` 写句柄错误串”“输出参数先校验 `out_samples`/`out_bytes` 非空并默认写 0”三条底线；
   - 第三方库在 `native/cmake/ThirdParty.cmake` 中以静态库接入、隐藏符号并配置前缀/宏，依赖版本写进根目录 `deps.env` 并更新 `deps.sha256`。
4. **Java 侧同步**：
   - `TelaAudioLibrary.java` 增加同名常量与方法签名（方法名必须与 C 函数名完全一致）；
   - 新增 `XxxEncoder` / `XxxDecoder`（实现 `AudioEncoder` / `AudioDecoder`，实现 `AutoCloseable` 幂等释放，错误统一走 `NativeAudio.check(rc, handle, op)`）；
   - `CodecType` 枚举若需同步可扩展。
5. **测试**：
   - `native/tests/test_ta.c` 添加正常编解码回路、参数边界、小缓冲、错误帧、NULL 输入断言，并验证音高类信号用 DFT 主峰而非过零率；
   - Java 侧添加 `XxxCodecTest`，离线合成 PCM 测试（零外网、零模型文件）。
