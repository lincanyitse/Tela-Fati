package io.github.lincanyitse.telafati.asr;

import io.github.lincanyitse.telafati.audio.SpeechSegment;
import java.util.concurrent.CompletableFuture;

/**
 * 可复用长连接的流式 ASR 会话（一次打开底层连接完成多轮切句识别，避免每句重复建连握手）。
 *
 * <p>通过 {@link AsrEngine#openStreamingSession} 打开。音频追加到「当前切句」，调用 {@link #endSegment()} 切句定稿； 下一次
 * {@link #push(SpeechSegment)} 自动开启下一切句。同一会话内各轮次严格串行执行，单轮内回调保证 partial 在 final 之前、 不同轮的
 * partial/final 不交错。
 */
public interface StreamingAsrSession extends AutoCloseable {

    /**
     * 向当前切句追加一段音频（非阻塞入队；同一轮内可多次 push 累积多段音频）。
     *
     * @param segment 语音段（16bit 单声道小端 PCM，实现内部按需重采样到模型上行采样率）
     * @throws IllegalStateException 会话已关闭或已发生不可恢复的会话级故障
     * @throws IllegalArgumentException 音频 PCM16 字节数为奇数
     */
    void push(SpeechSegment segment);

    /**
     * 结束当前切句并触发该句定稿，立即返回 future。两次 endSegment 之间没有非空音频 push 时视为空切句：不发网络帧、以空串完成。
     *
     * @return 该句定稿时完成（值为该句最终文本）的 future；失败、超时或会话关闭时异常完成
     * @throws IllegalStateException 会话已关闭
     */
    CompletableFuture<String> endSegment();

    /**
     * 推送一整段已切好的语音并立即结束该切句，等价于 {@code push(segment)} 后 {@code endSegment()}。
     *
     * @param segment 完整语音段（如外层 VAD 切好的 SpeechSegment）
     * @return 该句定稿时完成的 future
     */
    default CompletableFuture<String> pushSegment(SpeechSegment segment) {
        push(segment);
        return endSegment();
    }

    /**
     * 会话当前是否仍可用（未关闭且未发生协议/传输级故障）。长时间静默可能被服务端断开空闲连接，建议每轮开始前检查。
     *
     * @return 可用返回 true，已关闭或故障返回 false
     */
    boolean isOpen();

    /** 幂等关闭会话并立即释放底层连接（未完成的 {@link #endSegment()} future 以异常完成；用户主动关闭不触发 open 时的 onError 回调）。 */
    @Override
    void close();
}
