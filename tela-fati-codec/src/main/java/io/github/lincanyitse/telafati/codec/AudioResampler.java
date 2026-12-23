package io.github.lincanyitse.telafati.codec;

import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;
import io.github.lincanyitse.telafati.audio.Pcm16;
import io.github.lincanyitse.telafati.audio.PcmFrames;
import io.github.lincanyitse.telafati.codec.nativeapi.NativeAudio;
import io.github.lincanyitse.telafati.codec.nativeapi.TelaAudioLibrary;
import java.io.ByteArrayOutputStream;
import java.util.Objects;

/**
 * 有状态流式 PCM16 重采样器：默认基于 libsoxr（高质量抗混叠 sinc，支持流式 flush 完整排出滤波器尾部）， 备选 SpeexDSP 重采样引擎。
 *
 * <p>区别于无状态逐块线性插值重采样（跨块边界采样错位、混叠），本类内部跨调用保持滤波器状态， 任意大小的输入块分片都能得到与整段一次性重采样一致的高质量音频。
 */
public final class AudioResampler implements AutoCloseable {

    private final int inRate;
    private final int outRate;
    private final int channels;
    private final ResampleBackend backend;

    private Pointer handle;
    private boolean flushed;

    /**
     * 创建重采样器：后端自动选择（优先 soxr，未编译时回退 SpeexDSP），默认质量。
     *
     * @param inRate 输入采样率（Hz）
     * @param outRate 输出采样率（Hz）
     * @param channels 声道数（仅支持 1 或 2，不做混音）
     * @throws IllegalArgumentException 采样率非正或声道数非法时
     * @throws AudioCodecException 所选后端未编译时
     */
    public AudioResampler(int inRate, int outRate, int channels) {
        this(inRate, outRate, channels, ResampleBackend.AUTO, -1);
    }

    /**
     * 创建重采样器。
     *
     * @param inRate 输入采样率（Hz）
     * @param outRate 输出采样率（Hz）
     * @param channels 声道数（仅支持 1 或 2，不做混音）
     * @param backend 重采样后端；{@link ResampleBackend#AUTO} 时优先 soxr，否则 SpeexDSP
     * @param quality 质量等级，-1 表示后端默认值
     * @throws IllegalArgumentException 采样率非正或声道数非法时
     * @throws AudioCodecException 所选后端未编译时
     */
    public AudioResampler(
            int inRate, int outRate, int channels, ResampleBackend backend, int quality) {
        if (inRate <= 0 || outRate <= 0) throw new IllegalArgumentException("采样率必须为正");
        if (channels != 1 && channels != 2)
            throw new IllegalArgumentException("channels 仅支持 1 或 2");
        this.inRate = inRate;
        this.outRate = outRate;
        this.channels = channels;

        NativeAudio.ensureLoaded();
        ResampleBackend resolved = backend;
        if (resolved == ResampleBackend.AUTO) {
            resolved =
                    TelaAudioLibrary.ta_has_resample_backend(TelaAudioLibrary.TA_RESAMPLE_SOXR) == 1
                            ? ResampleBackend.SOXR
                            : ResampleBackend.SPEEXDSP;
        }
        if (TelaAudioLibrary.ta_has_resample_backend(resolved.code()) != 1) {
            throw new AudioCodecException(
                    TelaAudioLibrary.TA_ERR_NOT_SUPPORTED, "重采样后端未编译: " + resolved);
        }
        this.backend = resolved;

        PointerByReference ref = new PointerByReference();
        int rc =
                TelaAudioLibrary.ta_resampler_create(
                        inRate, outRate, channels, resolved.code(), quality, ref);
        if (rc != TelaAudioLibrary.TA_OK) {
            String msg =
                    ref.getValue() != null
                            ? TelaAudioLibrary.ta_resampler_last_error(ref.getValue())
                            : null;
            TelaAudioLibrary.ta_resampler_destroy(ref.getValue());
            throw new AudioCodecException(rc, "ta_resampler_create 失败 (" + rc + "): " + msg);
        }
        this.handle = ref.getValue();
    }

    /**
     * @return 实际解析后的重采样后端
     */
    public ResampleBackend backend() {
        return backend;
    }

    /**
     * @return 输入采样率（Hz）
     */
    public int inRate() {
        return inRate;
    }

    /**
     * @return 输出采样率（Hz）
     */
    public int outRate() {
        return outRate;
    }

    /**
     * @return 声道数（1 或 2）
     */
    public int channels() {
        return channels;
    }

    /** 输入 PCM16 LE 任意长度（采样点总数须为声道数整数倍），输出当前全部就绪的重采样 PCM16 LE。 */
    public synchronized byte[] process(byte[] pcm16Le) {
        checkOpen();
        Objects.requireNonNull(pcm16Le, "pcm16Le");
        if (flushed) throw new IllegalStateException("重采样器已 flush，请调用 reset() 后再输入");
        if (pcm16Le.length == 0) return new byte[0];
        if ((pcm16Le.length & 1) != 0) throw new IllegalArgumentException("PCM16 字节数必须为偶数");
        int totalSamples = pcm16Le.length / 2;
        if (totalSamples % channels != 0) {
            throw new IllegalArgumentException(
                    "样本数 (" + totalSamples + ") 须为声道数 (" + channels + ") 的整数倍");
        }
        if (inRate == outRate) return pcm16Le.clone();
        short[] in = Pcm16.toShorts(pcm16Le);

        ByteArrayOutputStream result = new ByteArrayOutputStream();
        int cap = Math.max(8192, (int) ((long) in.length * outRate / inRate) * 2 + 8192);
        short[] out = new short[cap];
        IntByReference outN = new IntByReference();

        checkRs(
                TelaAudioLibrary.ta_resampler_process(handle, in, in.length, out, out.length, outN),
                "process");
        appendShorts(result, out, outN.getValue());

        // 排干 C 内部输出 FIFO 余量（out_capacity 放不下时暂存的部分），避免积压
        for (int guard = 0; guard < 10000; guard++) {
            IntByReference more = new IntByReference();
            checkRs(
                    TelaAudioLibrary.ta_resampler_process(handle, null, 0, out, out.length, more),
                    "drain");
            int n = more.getValue();
            if (n <= 0) break;
            appendShorts(result, out, n);
        }
        return result.toByteArray();
    }

    /** 流结束：排出 libsoxr 滤波器延迟尾部并重置内部输出队列。返回残余尾部 PCM（可能多次迭代排干）。 */
    public synchronized byte[] flush() {
        checkOpen();
        if (flushed) return new byte[0];
        if (inRate == outRate) {
            flushed = true;
            return new byte[0];
        }
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        short[] out = new short[8192];
        for (int guard = 0; guard < 10000; guard++) {
            IntByReference outN = new IntByReference();
            checkRs(TelaAudioLibrary.ta_resampler_flush(handle, out, out.length, outN), "flush");
            int n = outN.getValue();
            if (n <= 0) break;
            appendShorts(result, out, n);
        }
        flushed = true;
        return result.toByteArray();
    }

    /** 重置滤波器状态并清除 flush 标记，可重新开始输入。 */
    public synchronized void reset() {
        checkOpen();
        checkRs(TelaAudioLibrary.ta_resampler_reset(handle), "reset");
        flushed = false;
    }

    private void checkRs(int rc, String op) {
        if (rc != TelaAudioLibrary.TA_OK) {
            String msg = TelaAudioLibrary.ta_resampler_last_error(handle);
            throw new AudioCodecException(rc, "resampler " + op + " 失败 (" + rc + "): " + msg);
        }
    }

    private static void appendShorts(ByteArrayOutputStream out, short[] buf, int n) {
        if (n > 0) out.writeBytes(Pcm16.fromShorts(buf, 0, n));
    }

    private void checkOpen() {
        if (handle == null) throw new IllegalStateException("AudioResampler 已关闭");
    }

    /** 一次性整段重采样（自动 process + flush 完整排出滤波器尾部，保留完整时长与末尾音频）。 */
    public static byte[] resample(byte[] pcm16Le, int fromRate, int toRate) {
        return resample(pcm16Le, fromRate, toRate, 1, ResampleBackend.AUTO);
    }

    /**
     * 一次性整段重采样（自动 process + flush，完整排出滤波器尾部）。
     *
     * @param pcm16Le PCM16 小端字节
     * @param fromRate 输入采样率（Hz）
     * @param toRate 输出采样率（Hz）
     * @param channels 声道数（1 或 2）
     * @return 重采样后的 PCM16 小端字节；输入输出采样率相同时原样返回克隆
     */
    public static byte[] resample(byte[] pcm16Le, int fromRate, int toRate, int channels) {
        return resample(pcm16Le, fromRate, toRate, channels, ResampleBackend.AUTO);
    }

    /**
     * 一次性整段重采样（自动 process + flush，完整排出滤波器尾部）。
     *
     * @param pcm16Le PCM16 小端字节
     * @param fromRate 输入采样率（Hz）
     * @param toRate 输出采样率（Hz）
     * @param channels 声道数（1 或 2）
     * @param backend 重采样后端
     * @return 重采样后的 PCM16 小端字节；输入输出采样率相同时原样返回克隆
     */
    public static byte[] resample(
            byte[] pcm16Le, int fromRate, int toRate, int channels, ResampleBackend backend) {
        Objects.requireNonNull(pcm16Le, "pcm16Le");
        if (fromRate == toRate || pcm16Le.length == 0) return pcm16Le.clone();
        try (AudioResampler r = new AudioResampler(fromRate, toRate, channels, backend, -1)) {
            byte[] a = r.process(pcm16Le);
            byte[] b = r.flush();
            if (b.length == 0) return a;
            return PcmFrames.concat(a, b);
        }
    }

    @Override
    public synchronized void close() {
        if (handle != null) {
            TelaAudioLibrary.ta_resampler_destroy(handle);
            handle = null;
        }
    }
}
