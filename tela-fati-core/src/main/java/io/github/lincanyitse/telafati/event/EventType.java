package io.github.lincanyitse.telafati.event;

/**
 * 事件类型：标识一条 {@link TelaFatiEvent} 在语音流水线中的语义。
 */
public enum EventType {

    /** VAD 检测到语音开始 */
    SPEECH_START,

    /** VAD 检测到语音结束 */
    SPEECH_END,

    /** VAD 切分出一个完整语音段（VadEvent 携带段数据） */
    SPEECH_SEGMENT,

    /** ASR 中间识别结果 */
    PARTIAL_TRANSCRIPT,

    /** ASR 最终识别结果 */
    FINAL_TRANSCRIPT,

    /** LLM 流式输出增量 */
    LLM_DELTA,

    /** LLM 输出完成 */
    LLM_DONE,

    /** TTS 合成出的音频帧 */
    TTS_AUDIO,

    /** 任一环节发生错误 */
    ERROR
}
