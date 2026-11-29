package io.github.lincanyitse.telafati.starter;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Tela Fati 配置属性。
 */
@ConfigurationProperties("tela.fati")
public class TelaFatiProperties {

    /** Ollama（OpenAI 兼容接口）配置 */
    private Ollama ollama = new Ollama();

    /** 云端 LLM（OpenAI 兼容）配置 */
    private Llm llm = new Llm();

    /** sherpa-onnx TTS 模型配置 */
    private Tts tts = new Tts();

    /** silero VAD 模型配置 */
    private Vad vad = new Vad();

    /** ASR 模型配置 */
    private Asr asr = new Asr();

    /** OpenAI Realtime 兼容服务端配置 */
    private Realtime realtime = new Realtime();

    /** xiaozhi-esp32 协议服务端配置 */
    private Xiaozhi xiaozhi = new Xiaozhi();

    public Ollama getOllama() {
        return ollama;
    }

    public void setOllama(Ollama ollama) {
        this.ollama = ollama;
    }

    public Llm getLlm() {
        return llm;
    }

    public void setLlm(Llm llm) {
        this.llm = llm;
    }

    public Tts getTts() {
        return tts;
    }

    public void setTts(Tts tts) {
        this.tts = tts;
    }

    public Vad getVad() {
        return vad;
    }

    public void setVad(Vad vad) {
        this.vad = vad;
    }

    public Asr getAsr() {
        return asr;
    }

    public void setAsr(Asr asr) {
        this.asr = asr;
    }

    public Realtime getRealtime() {
        return realtime;
    }

    public void setRealtime(Realtime realtime) {
        this.realtime = realtime;
    }

    public Xiaozhi getXiaozhi() {
        return xiaozhi;
    }

    public void setXiaozhi(Xiaozhi xiaozhi) {
        this.xiaozhi = xiaozhi;
    }

    public static class Ollama {
        /** 服务地址，如 http://localhost:11434 */
        private String baseUrl = "http://localhost:11434";
        /** 模型名，如 qwen2.5:7b */
        private String model = "qwen2.5:7b";

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public String getModel() {
            return model;
        }

        public void setModel(String model) {
            this.model = model;
        }
    }

    public static class Llm {
        /** 提供方：ollama（默认，本地）或 openai（OpenAI 兼容云端） */
        private String provider = "ollama";
        /** 服务地址，provider=openai 时缺省 https://api.openai.com */
        private String baseUrl = "";
        /** API Key（云端必填，本地可空） */
        private String apiKey = "";
        /** 模型名，provider=openai 时缺省 gpt-4o-mini */
        private String model = "";

        public String getProvider() {
            return provider;
        }

        public void setProvider(String provider) {
            this.provider = provider;
        }

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }

        public String getModel() {
            return model;
        }

        public void setModel(String model) {
            this.model = model;
        }
    }

    public static class Tts {
        /** 引擎提供方：local（sherpa-onnx，默认）或 edge（云端 Edge TTS） */
        private String provider = "local";
        /** 模型文件路径（如 vits-melo-tts-zh_en/model.onnx），provider=local 必填 */
        private String modelPath;
        /** tokens.txt 路径 */
        private String tokensPath;
        /** lexicon.txt 路径（模型无词表时留空） */
        private String lexiconPath = "";
        /** Edge TTS 音色，如 zh-CN-XiaoxiaoNeural */
        private String voice = "zh-CN-XiaoxiaoNeural";

        public String getProvider() {
            return provider;
        }

        public void setProvider(String provider) {
            this.provider = provider;
        }

        public String getModelPath() {
            return modelPath;
        }

        public void setModelPath(String modelPath) {
            this.modelPath = modelPath;
        }

        public String getTokensPath() {
            return tokensPath;
        }

        public void setTokensPath(String tokensPath) {
            this.tokensPath = tokensPath;
        }

        public String getLexiconPath() {
            return lexiconPath;
        }

        public void setLexiconPath(String lexiconPath) {
            this.lexiconPath = lexiconPath;
        }

        public String getVoice() {
            return voice;
        }

        public void setVoice(String voice) {
            this.voice = voice;
        }
    }

    public static class Realtime {
        /** 是否启用 /v1/realtime WebSocket 端点(需四引擎齐备) */
        private boolean enabled = false;
        /** 可选 Bearer 鉴权;为空不校验 */
        private String apiKey = "";

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }
    }

    public static class Xiaozhi {
        /** 是否启用 /xiaozhi/v1/ WebSocket 端点(需四引擎齐备) */
        private boolean enabled = false;
        /** 可选 Bearer 鉴权(校验设备 Authorization 头);为空不校验 */
        private String apiKey = "";
        /** 服务端唤醒词(realtime 模式) */
        private WakeWord wakeWord = new WakeWord();

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }

        public WakeWord getWakeWord() {
            return wakeWord;
        }

        public void setWakeWord(WakeWord wakeWord) {
            this.wakeWord = wakeWord;
        }
    }

    public static class WakeWord {
        /** sherpa-onnx KWS 模型目录;配置即启用服务端唤醒(realtime 模式) */
        private String modelDir = "";
        /** 唤醒词定义文件(音素 @文本,每行一条);缺省 modelDir/keywords.txt */
        private String keywordsFile = "";
        /** 对话静默超时(秒),超时回到待唤醒状态 */
        private int sessionTimeoutSeconds = 30;

        public String getModelDir() {
            return modelDir;
        }

        public void setModelDir(String modelDir) {
            this.modelDir = modelDir;
        }

        public String getKeywordsFile() {
            return keywordsFile;
        }

        public void setKeywordsFile(String keywordsFile) {
            this.keywordsFile = keywordsFile;
        }

        public int getSessionTimeoutSeconds() {
            return sessionTimeoutSeconds;
        }

        public void setSessionTimeoutSeconds(int sessionTimeoutSeconds) {
            this.sessionTimeoutSeconds = sessionTimeoutSeconds;
        }
    }

    public static class Vad {
        /** silero_vad.onnx 路径，配置即启用 */
        private String modelPath;

        public String getModelPath() {
            return modelPath;
        }

        public void setModelPath(String modelPath) {
            this.modelPath = modelPath;
        }
    }

    public static class Asr {
        /** 引擎：streaming（流式 zipformer，默认）或 offline（SenseVoice） */
        private String provider = "streaming";
        /** 模型目录：streaming 含 encoder/decoder/joiner+tokens；offline 为 sense-voice 结构 */
        private String modelDir;

        public String getProvider() {
            return provider;
        }

        public void setProvider(String provider) {
            this.provider = provider;
        }

        public String getModelDir() {
            return modelDir;
        }

        public void setModelDir(String modelDir) {
            this.modelDir = modelDir;
        }
    }
}
