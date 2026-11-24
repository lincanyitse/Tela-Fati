package io.github.lincanyitse.telafati.starter;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Tela Fati 配置属性。
 */
@ConfigurationProperties("tela.fati")
public class TelaFatiProperties {

    /** Ollama（OpenAI 兼容接口）配置 */
    private Ollama ollama = new Ollama();

    /** sherpa-onnx TTS 模型配置 */
    private Tts tts = new Tts();

    public Ollama getOllama() {
        return ollama;
    }

    public void setOllama(Ollama ollama) {
        this.ollama = ollama;
    }

    public Tts getTts() {
        return tts;
    }

    public void setTts(Tts tts) {
        this.tts = tts;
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
}
