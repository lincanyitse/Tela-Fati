package io.github.lincanyitse.telafati.event;

/** TelaFati 全链路事件类型：VAD 输出语音活动与切分事件，ASR 输出识别结果，LLM 输出增量与完成事件，TTS 输出音频。 */
public enum EventType {
    /** 检测到语音活动开始（首窗即发，供 barge-in 打断）。 */
    SPEECH_START,
    /** 当前语音段结束（静音挂起或达到最大句长）。 */
    SPEECH_END,
    /** 携带完整切分出的 {@code SpeechSegment}。 */
    SPEECH_SEGMENT,
    /** ASR 中间（非定稿）识别结果。 */
    PARTIAL_TRANSCRIPT,
    /** ASR 定稿识别结果。 */
    FINAL_TRANSCRIPT,
    /** LLM 流式输出增量文本。 */
    LLM_DELTA,
    /** LLM 生成完成（携带全文与结束原因）。 */
    LLM_DONE,
    /** LLM 产出的单次完整工具调用（参数分片已聚合完成）。 */
    TOOL_CALL,
    /** TTS 合成出的音频块。 */
    TTS_AUDIO,
    /** 任意环节发生错误。 */
    ERROR
}
