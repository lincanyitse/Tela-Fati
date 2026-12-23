package io.github.lincanyitse.telafati.codec.nativeapi;

import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;

/**
 * JNA Direct Mapping 原生绑定：直接映射自研 C wrapper 动态库导出的 {@code ta_*} 函数。
 *
 * <p>本类是 {@code native/include/tela_audio.h} 的 JNA Direct Mapping 镜像：方法名与 C 导出符号同名，
 * 不使用接口代理（Standard Mapping），由 {@link NativeAudio#ensureLoaded()} 通过 {@code
 * Native.register(TelaAudioLibrary.class, lib)} 绑定到确切的动态库实例。
 *
 * <p>参数约定：PCM 缓冲的计数单位是 int16 采样值个数而非字节数；ABI 兼容性由 {@link NativeAudio#ensureLoaded()} 校验 {@link
 * #ABI_VERSION} 保证。
 */
public final class TelaAudioLibrary {

    private TelaAudioLibrary() {}

    /** 期望的 ABI 版本（加载时与 native 侧 {@code ta_abi_version()} 校验，不匹配则拒绝加载）。 */
    public static final int ABI_VERSION = 0x00010000;

    /** ABI 版本字符串形式（临时解压缓存目录命名用）。 */
    public static final String ABI_VERSION_HEX = "1.0.0";

    /** 编解码器类型 ID（对应 C 层 {@code TA_CODEC_*}）。 */
    public static final int TA_CODEC_UNKNOWN = 0;

    public static final int TA_CODEC_OPUS = 1;
    public static final int TA_CODEC_MP3 = 2;
    public static final int TA_CODEC_SPEEX = 3;
    public static final int TA_CODEC_WAV = 4;
    public static final int TA_CODEC_PREPROCESS = 5;

    /** 编解码方向 ID。 */
    public static final int TA_DIR_ENCODE = 1;

    public static final int TA_DIR_DECODE = 2;

    /** 重采样后端 ID。 */
    public static final int TA_RESAMPLE_AUTO = 0;

    public static final int TA_RESAMPLE_SOXR = 1;
    public static final int TA_RESAMPLE_SPEEXDSP = 2;

    /** 句柄整型参数 ID：基础流参数（采样率/声道/码率/输出采样率）。 */
    public static final int TA_PARAM_SAMPLE_RATE = 1001;

    public static final int TA_PARAM_CHANNELS = 1002;
    public static final int TA_PARAM_BITRATE = 1003;
    public static final int TA_PARAM_OUT_SAMPLE_RATE = 1004;

    /** 句柄整型参数 ID：帧参数（帧时长/帧样本数/帧字节数/lookahead）。 */
    public static final int TA_PARAM_FRAME_DURATION_MS = 2001;

    public static final int TA_PARAM_FRAME_SIZE_SAMPLES = 2002;
    public static final int TA_PARAM_FRAME_BYTES = 2003;
    public static final int TA_PARAM_LOOKAHEAD = 2004;

    /** 句柄整型参数 ID：编码质量与预处理开关（VBR 质量/复杂度/VBR/降噪/AGC/去混响/VAD/质量）。 */
    public static final int TA_PARAM_VBR_QUALITY = 3001;

    public static final int TA_PARAM_COMPLEXITY = 3002;
    public static final int TA_PARAM_VBR = 3003;
    public static final int TA_PARAM_DENOISE = 3004;
    public static final int TA_PARAM_AGC = 3005;
    public static final int TA_PARAM_DEREVERB = 3006;
    public static final int TA_PARAM_VAD = 3007;
    public static final int TA_PARAM_QUALITY = 3008;

    /** 句柄参数 ID：各编解码器专用参数（Opus 应用模式/信号类型/二进制头数据/长度头处理）。 */
    public static final int TA_PARAM_APPLICATION = 4001;

    public static final int TA_PARAM_OPUS_SIGNAL = 4002;
    public static final int TA_PARAM_HEADER_DATA = 4003;
    public static final int TA_PARAM_STRIP_LENGTH_HEADER = 4004;
    public static final int TA_PARAM_ADD_LENGTH_HEADER = 4005;

    /** 句柄整型参数 ID：内部 PCM 队列状态查询。 */
    public static final int TA_PARAM_PCM_AVAILABLE = 5001;

    public static final int TA_PARAM_PCM_PENDING = 5002;

    /** 返回码：成功。 */
    public static final int TA_OK = 0;

    public static final int TA_ERR_UNKNOWN = -1;
    public static final int TA_ERR_INVALID_PARAM = -2;
    public static final int TA_ERR_INVALID_HANDLE = -3;
    public static final int TA_ERR_INIT_FAILED = -4;
    public static final int TA_ERR_ENCODE_FAILED = -5;
    public static final int TA_ERR_DECODE_FAILED = -6;
    public static final int TA_ERR_BUFFER_TOO_SMALL = -7;
    public static final int TA_ERR_NOT_SUPPORTED = -8;
    public static final int TA_ERR_BAD_STATE = -9;
    public static final int TA_ERR_OUT_OF_MEMORY = -10;

    /** 返回 native 侧 ABI 版本（加载时与 {@link #ABI_VERSION} 校验）。 */
    public static native int ta_abi_version();

    /** 返回 native 库版本字符串。 */
    public static native String ta_version();

    /** 查询指定类型/方向的编解码是否已编译（1 表示支持）。 */
    public static native int ta_has_codec(int codec_type, int direction);

    /** 查询指定重采样后端是否已编译（1 表示支持）。 */
    public static native int ta_has_resample_backend(int backend);

    /** 返回错误码对应的描述字符串。 */
    public static native String ta_error_string(int error_code);

    /** 创建指定类型与方向的编解码句柄。 */
    public static native int ta_create(
            int codec_type, int direction, PointerByReference out_handle);

    /** 设置句柄整型参数。 */
    public static native int ta_set_int(Pointer handle, int param_id, int value);

    /** 读取句柄整型参数。 */
    public static native int ta_get_int(Pointer handle, int param_id, IntByReference value);

    /** 写入句柄二进制参数。 */
    public static native int ta_set_data(Pointer handle, int param_id, byte[] data, int size);

    /** 读取句柄二进制参数（{@code data} 传 null 时仅回写所需长度）。 */
    public static native int ta_get_data(
            Pointer handle, int param_id, byte[] data, IntByReference size);

    /** 打开句柄：应用参数并初始化底层编解码器。 */
    public static native int ta_open(Pointer handle);

    /** 重置句柄内部状态（流式编码/解码复用）。 */
    public static native int ta_reset(Pointer handle);

    /** 销毁句柄并释放底层资源。 */
    public static native int ta_destroy(Pointer handle);

    /** 返回句柄最近一次错误的描述。 */
    public static native String ta_last_error(Pointer handle);

    /** 编码一帧/一段 PCM16 为单个包（Opus/Speex）；{@code in_samples} 为 int16 采样值个数。 */
    public static native int ta_encode_packet(
            Pointer handle,
            short[] pcm,
            int in_samples,
            byte[] out,
            int out_capacity,
            IntByReference out_bytes);

    /** 解码单个包为 PCM16 采样。 */
    public static native int ta_decode_packet(
            Pointer handle,
            byte[] data,
            int size,
            short[] out_pcm,
            int out_capacity,
            IntByReference out_samples);

    /** Opus 前向纠错：用下一包恢复上一丢包。 */
    public static native int ta_decode_fec(
            Pointer handle,
            byte[] data,
            int size,
            short[] out_pcm,
            int out_capacity,
            IntByReference out_samples);

    /** 计算给定采样数编码所需的输出上界字节数。 */
    public static native int ta_encode_bound(Pointer handle, int in_samples);

    /** 流式编码任意长度 PCM16（MP3 等流式编码器）。 */
    public static native int ta_encode_stream(
            Pointer handle,
            short[] pcm,
            int in_samples,
            byte[] out,
            int out_capacity,
            IntByReference out_bytes);

    /** 冲刷编码器内部缓存并收尾比特流。 */
    public static native int ta_flush_encoder(
            Pointer handle, byte[] out, int out_capacity, IntByReference out_bytes);

    /** 流式解码任意长度编码字节（MP3）。 */
    public static native int ta_decode_stream(
            Pointer handle,
            byte[] data,
            int size,
            short[] out_pcm,
            int out_capacity,
            IntByReference out_samples);

    /** 读取流式解码器内部 PCM 队列（排干 FIFO）。 */
    public static native int ta_read_pcm(
            Pointer handle, short[] out_pcm, int out_capacity, IntByReference out_samples);

    /** SpeexDSP 预处理一段 PCM16（降噪/AGC/去混响/VAD）。 */
    public static native int ta_process_pcm(
            Pointer handle,
            short[] in_pcm,
            int in_samples,
            short[] out_pcm,
            int out_capacity,
            IntByReference out_samples);

    /** 创建重采样器句柄。 */
    public static native int ta_resampler_create(
            int in_rate,
            int out_rate,
            int channels,
            int backend,
            int quality,
            PointerByReference out_handle);

    /** 处理一段 PCM16 并重采样；{@code in_pcm} 传 null 时排干内部输出 FIFO。 */
    public static native int ta_resampler_process(
            Pointer handle,
            short[] in_pcm,
            int in_samples,
            short[] out_pcm,
            int out_capacity,
            IntByReference out_samples);

    /** 排出滤波器延迟尾部（流结束时调用）。 */
    public static native int ta_resampler_flush(
            Pointer handle, short[] out_pcm, int out_capacity, IntByReference out_samples);

    /** 重置重采样器状态。 */
    public static native int ta_resampler_reset(Pointer handle);

    /** 销毁重采样器句柄。 */
    public static native int ta_resampler_destroy(Pointer handle);

    /** 返回重采样器最近一次错误的描述。 */
    public static native String ta_resampler_last_error(Pointer handle);

    /** 生成 WAV 文件头。 */
    public static native int ta_wav_header(
            int sample_rate, int channels, int data_bytes, byte[] out, int out_capacity);

    /** 一次性封装：PCM16 编码并封装为目标格式容器。 */
    public static native int ta_encapsulate(
            int codec_type,
            int sample_rate,
            int channels,
            byte[] in_data,
            int in_size,
            byte[] out_buffer,
            int out_capacity,
            IntByReference out_size);
}
