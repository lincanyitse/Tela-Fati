package io.github.lincanyitse.telafati.starter;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Tela Fati 配置属性（前缀 {@code tela.fati}）。
 *
 * <p>字段上的 Javadoc 会被 {@code spring-boot-configuration-processor} 提取到 {@code
 * META-INF/spring-configuration-metadata.json}，决定 IDE 编写 {@code application.yml} 时的中文自动补全提示；普通
 * getter/setter 刻意保持无 Javadoc。
 */
@ConfigurationProperties("tela.fati")
public class TelaFatiProperties {

    /** Ollama 本地 LLM 配置（provider=ollama 时生效）。 */
    private Ollama ollama = new Ollama();

    /** OpenAI 兼容云端 LLM 配置（provider=openai 时读取）。 */
    private Llm llm = new Llm();

    /** TTS 配置：local（sherpa-onnx vits，需模型路径）或 edge（云端 Edge TTS）。 */
    private Tts tts = new Tts();

    /** VAD 配置：默认内置零模型 adaptive，或配置 model-path 启用 sherpa silero。 */
    private Vad vad = new Vad();

    /** ASR 配置：streaming（流式 zipformer）或 offline（SenseVoice），需 model-dir。 */
    private Asr asr = new Asr();

    /** 编解码配置：Opus 上下行采样率/码率/帧长与重采样后端（xiaozhi 等端点使用）。 */
    private Codec codec = new Codec();

    /** OpenAI Realtime 兼容 WebSocket 端点开关与鉴权。 */
    private Realtime realtime = new Realtime();

    /** xiaozhi-esp32 协议 WebSocket 端点开关与鉴权。 */
    private Xiaozhi xiaozhi = new Xiaozhi();

    /** 服务端 KWS 唤醒词守门配置（xiaozhi realtime 模式，需 sherpa KWS 模型目录）。 */
    private WakeWord wakeWord = new WakeWord();

    /** 全进程同时允许的语音会话上限（realtime 与 xiaozhi 端点共享），默认 1 */
    private int maxSessions = 1;

    /**
     * 动态供应商注册表：键为自定义名称，值为松散参数 Map（必填 type 指定协议或预设类型，其余键如 base-url/api-key/model 等由
     * ProviderEngineFactory 校验解析）。在 tela.fati.llm.provider、tts.provider、asr.provider
     * 中填写同名键即可选用；键名支持中划线/下划线/驼峰等价读取。
     */
    private Map<String, Map<String, Object>> providers = new LinkedHashMap<>();

    /** 离线标点恢复后处理配置（sherpa CT-Transformer 模型，包装自动装配的 ASR 完整句结果）。 */
    private Punctuation punctuation = new Punctuation();

    public Map<String, Map<String, Object>> getProviders() {
        return providers;
    }

    public void setProviders(Map<String, Map<String, Object>> providers) {
        this.providers = providers != null ? providers : new LinkedHashMap<>();
    }

    public Punctuation getPunctuation() {
        return punctuation;
    }

    public void setPunctuation(Punctuation punctuation) {
        this.punctuation = punctuation;
    }

    /** 离线标点恢复配置（{@code tela.fati.punctuation}）。 */
    public static class Punctuation {

        /** 是否对自动装配的 ASR 结果补充标点，默认 false。 */
        private boolean enabled = false;

        /** CT-Transformer 标点模型 .onnx 路径；容器中提供自定义 PunctuationRestorer Bean 时可留空。 */
        private String modelPath;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getModelPath() {
            return modelPath;
        }

        public void setModelPath(String modelPath) {
            this.modelPath = modelPath;
        }
    }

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

    public Codec getCodec() {
        return codec;
    }

    public void setCodec(Codec codec) {
        this.codec = codec;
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

    public WakeWord getWakeWord() {
        return wakeWord;
    }

    public void setWakeWord(WakeWord wakeWord) {
        this.wakeWord = wakeWord;
    }

    public int getMaxSessions() {
        return maxSessions;
    }

    public void setMaxSessions(int maxSessions) {
        this.maxSessions = maxSessions;
    }

    /** Ollama 本地 LLM 配置（{@code tela.fati.ollama}）。 */
    public static class Ollama {

        /** Ollama 服务地址，默认 http://localhost:11434。 */
        private String baseUrl = "http://localhost:11434";

        /** Ollama 模型名，默认 qwen2.5:7b。 */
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

    /** OpenAI 兼容云端 LLM 配置（{@code tela.fati.llm}），仅 provider=openai 时读取。 */
    public static class Llm {

        /** LLM 提供方：ollama（默认，本地）、openai（OpenAI 兼容云端）或 tela.fati.providers 下的注册名。 */
        private String provider = "ollama";

        /** OpenAI 兼容 API 地址（如 https://api.deepseek.com），留空使用引擎内置默认。 */
        private String baseUrl;

        /** API 密钥。 */
        private String apiKey;

        /** 模型名，留空使用引擎内置默认。 */
        private String model;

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

    /** TTS 配置（{@code tela.fati.tts}）。 */
    public static class Tts {

        /** TTS 提供方：local（默认，sherpa-onnx vits）、edge（云端 Edge TTS MP3）或 tela.fati.providers 下的注册名。 */
        private String provider = "local";

        /** 本地 VITS 模型路径（.onnx），配置后装配 SherpaTtsEngine。 */
        private String modelPath;

        /** VITS tokens 词典路径。 */
        private String tokensPath;

        /** VITS 词法文件路径（可选）。 */
        private String lexiconPath;

        /** Edge TTS 语音名，默认 zh-CN-XiaoxiaoNeural。 */
        private String voice = "zh-CN-XiaoxiaoNeural";

        /** Edge TTS 语速，默认 +0%。 */
        private String rate = "+0%";

        /** Edge TTS 音高，默认 +0Hz。 */
        private String pitch = "+0Hz";

        /** Edge TTS 音量，默认 +0%。 */
        private String volume = "+0%";

        /**
         * 服务端使用 PCM 归一化输出时的目标采样率，默认 24000。
         *
         * <p>注意：当前版本协议端点未直接读取该字段——xiaozhi 实际下行采样率取 {@code codec.downlink-sample-rate}，Realtime 端点固定
         * 24kHz。
         */
        private int pcmTargetRate = 24000;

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

        public String getRate() {
            return rate;
        }

        public void setRate(String rate) {
            this.rate = rate;
        }

        public String getPitch() {
            return pitch;
        }

        public void setPitch(String pitch) {
            this.pitch = pitch;
        }

        public String getVolume() {
            return volume;
        }

        public void setVolume(String volume) {
            this.volume = volume;
        }

        public int getPcmTargetRate() {
            return pcmTargetRate;
        }

        public void setPcmTargetRate(int pcmTargetRate) {
            this.pcmTargetRate = pcmTargetRate;
        }
    }

    /** VAD 配置（{@code tela.fati.vad}）。 */
    public static class Vad {

        /** VAD 提供方：adaptive（默认，内置零模型自适应）或 silero（需 model-path）。 */
        private String provider = "adaptive";

        /** sherpa silero VAD 模型路径（.onnx）；配置后且 provider 非 adaptive 时装配 SherpaVadEngine。 */
        private String modelPath;

        /** VAD 输入采样率，默认 16000。 */
        private int sampleRate = 16000;

        /** 分析窗口毫秒数，默认 20（当前默认装配未直接传给 AdaptiveVadEngine，预留调参）。 */
        private int windowMs = 20;

        /** 语音判定阈值，默认 0.5（当前默认装配未直接传给 AdaptiveVadEngine，预留调参）。 */
        private float threshold = 0.5f;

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

        public int getSampleRate() {
            return sampleRate;
        }

        public void setSampleRate(int sampleRate) {
            this.sampleRate = sampleRate;
        }

        public int getWindowMs() {
            return windowMs;
        }

        public void setWindowMs(int windowMs) {
            this.windowMs = windowMs;
        }

        public float getThreshold() {
            return threshold;
        }

        public void setThreshold(float threshold) {
            this.threshold = threshold;
        }
    }

    /** ASR 配置（{@code tela.fati.asr}）。 */
    public static class Asr {

        /** ASR 提供方：streaming（默认，流式 zipformer）、offline（SenseVoice）或 tela.fati.providers 下的注册名。 */
        private String provider = "streaming";

        /** sherpa 模型目录，配置后装配对应 ASR 引擎。 */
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

    /** Opus 编解码与重采样配置（{@code tela.fati.codec}），xiaozhi 端点使用。 */
    public static class Codec {

        /** 设备上行 Opus 解码后 PCM 采样率（hello 协商可调整），默认 16000。 */
        private int uplinkSampleRate = 16000;

        /** 服务端下行 PCM/Opus 采样率，默认 24000。 */
        private int downlinkSampleRate = 24000;

        /** 下行 Opus 码率（bps），默认 24000。 */
        private int downlinkBitrate = 24000;

        /** 下行 Opus 帧长（毫秒），默认 60。 */
        private int downlinkFrameDurationMs = 60;

        /** 下行 Opus 帧发送节奏（毫秒），默认 55。 */
        private int pacingMs = 55;

        /** 重采样后端：auto（默认）/ soxr / speexdsp。 */
        private String resampleBackend = "auto";

        public int getUplinkSampleRate() {
            return uplinkSampleRate;
        }

        public void setUplinkSampleRate(int uplinkSampleRate) {
            this.uplinkSampleRate = uplinkSampleRate;
        }

        public int getDownlinkSampleRate() {
            return downlinkSampleRate;
        }

        public void setDownlinkSampleRate(int downlinkSampleRate) {
            this.downlinkSampleRate = downlinkSampleRate;
        }

        public int getDownlinkBitrate() {
            return downlinkBitrate;
        }

        public void setDownlinkBitrate(int downlinkBitrate) {
            this.downlinkBitrate = downlinkBitrate;
        }

        public int getDownlinkFrameDurationMs() {
            return downlinkFrameDurationMs;
        }

        public void setDownlinkFrameDurationMs(int downlinkFrameDurationMs) {
            this.downlinkFrameDurationMs = downlinkFrameDurationMs;
        }

        public int getPacingMs() {
            return pacingMs;
        }

        public void setPacingMs(int pacingMs) {
            this.pacingMs = pacingMs;
        }

        public String getResampleBackend() {
            return resampleBackend;
        }

        public void setResampleBackend(String resampleBackend) {
            this.resampleBackend = resampleBackend;
        }
    }

    /** OpenAI Realtime 兼容端点配置（{@code tela.fati.realtime}）。 */
    public static class Realtime {

        /** 是否启用 {@code /v1/realtime} WebSocket 端点，默认 false。 */
        private boolean enabled = false;

        /** Bearer 鉴权密钥；空表示不鉴权。 */
        private String apiKey;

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

    /** xiaozhi-esp32 协议端点配置（{@code tela.fati.xiaozhi}）。 */
    public static class Xiaozhi {

        /** 是否启用 {@code /xiaozhi/v1/} WebSocket 端点，默认 false。 */
        private boolean enabled = false;

        /** Bearer 鉴权密钥；空表示不鉴权。 */
        private String apiKey;

        /** 内嵌 MQTT + UDP 传输桥配置（独立于 WebSocket 端点开关）。 */
        private Mqtt mqtt = new Mqtt();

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

        public Mqtt getMqtt() {
            return mqtt;
        }

        public void setMqtt(Mqtt mqtt) {
            this.mqtt = mqtt == null ? new Mqtt() : mqtt;
        }
    }

    /** xiaozhi MQTT + UDP 传输桥配置（{@code tela.fati.xiaozhi.mqtt}，需存在 tela-fati-mqtt 模块）。 */
    public static class Mqtt {

        /** 是否启用内嵌 MQTT Broker 与 UDP 音频网关，默认 false。 */
        private boolean enabled = false;

        /** MQTT TCP 与 UDP Socket 绑定地址，默认 0.0.0.0。 */
        private String bindAddress = "0.0.0.0";

        /** MQTT 3.1.1 TCP 监听端口（0 表示随机端口），默认 1883。 */
        private int port = 1883;

        /** UDP 音频监听端口（0 表示随机端口），默认 8884。 */
        private int udpPort = 8884;

        /** 下发给设备的公网/可达 UDP 地址（udp.server）；留空自动取设备 MQTT 连接的服务端本地地址。 */
        private String publicHost;

        /** 静态 MQTT 用户名；与 password 任一非空时强制校验 CONNECT 凭据。 */
        private String username;

        /** 静态 MQTT 密码（常量时间比对，不写入日志）。 */
        private String password;

        /**
         * 下行 JSON 的 MQTT PUBLISH topic 模板，支持 {clientId}、{mac} 占位符；空默认 devices/p2p/&lt;mac下划线&gt;。
         */
        private String replyTopic;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getBindAddress() {
            return bindAddress;
        }

        public void setBindAddress(String bindAddress) {
            this.bindAddress = bindAddress;
        }

        public int getPort() {
            return port;
        }

        public void setPort(int port) {
            this.port = port;
        }

        public int getUdpPort() {
            return udpPort;
        }

        public void setUdpPort(int udpPort) {
            this.udpPort = udpPort;
        }

        public String getPublicHost() {
            return publicHost;
        }

        public void setPublicHost(String publicHost) {
            this.publicHost = publicHost;
        }

        public String getUsername() {
            return username;
        }

        public void setUsername(String username) {
            this.username = username;
        }

        public String getPassword() {
            return password;
        }

        public void setPassword(String password) {
            this.password = password;
        }

        public String getReplyTopic() {
            return replyTopic;
        }

        public void setReplyTopic(String replyTopic) {
            this.replyTopic = replyTopic;
        }
    }

    /** 服务端 KWS 唤醒词守门配置（{@code tela.fati.wake-word}），xiaozhi realtime 模式使用。 */
    public static class WakeWord {

        /** sherpa KWS 模型目录；配置后启用服务端唤醒词守门，否则门恒开放。 */
        private String modelDir;

        /** 关键词文件路径（可选，缺省使用模型目录默认）。 */
        private String keywordsFile;

        /** 对话静默超时秒数，超时自动回到待唤醒状态，默认 30。 */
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
}
