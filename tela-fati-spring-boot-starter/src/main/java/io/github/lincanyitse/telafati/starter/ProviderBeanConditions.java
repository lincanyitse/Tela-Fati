package io.github.lincanyitse.telafati.starter;

import io.github.lincanyitse.telafati.config.ProviderSpec;
import java.util.Map;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * ASR / TTS 引擎 Bean 的自定义装配条件：避免用“方法返回 null”方式表达不装配（Spring 对返回 null 的 {@code @Bean} 会注册 NullBean 并干扰
 * {@code @ConditionalOnMissingBean} 与类型注入）。 条件中用 {@link Binder} 直接读 Environment，兼容 YAML、properties
 * 与环境变量松散绑定， 不要求 {@code TelaFatiProperties} 已提前实例化。
 */
final class ProviderBeanConditions {

    private ProviderBeanConditions() {}

    /** ASR：配置了非空 model-dir 或 asr.provider 命中 providers 注册表时创建 Bean。 */
    static final class AsrCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            Binder binder = Binder.get(context.getEnvironment());
            String modelDir = binder.bind("tela.fati.asr.model-dir", String.class).orElse(null);
            if (modelDir != null && !modelDir.isBlank()) return true;
            String provider =
                    binder.bind("tela.fati.asr.provider", String.class).orElse("streaming");
            return registryContains(binder, provider);
        }
    }

    /** TTS：tts.provider 命中 providers 注册表、等于 edge，或配置了非空 model-path 时创建 Bean。 */
    static final class TtsCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            Binder binder = Binder.get(context.getEnvironment());
            String provider = binder.bind("tela.fati.tts.provider", String.class).orElse("local");
            if ("edge".equalsIgnoreCase(provider) || registryContains(binder, provider))
                return true;
            String modelPath = binder.bind("tela.fati.tts.model-path", String.class).orElse(null);
            return modelPath != null && !modelPath.isBlank();
        }
    }

    @SuppressWarnings("unchecked")
    static boolean registryContains(Binder binder, String provider) {
        if (provider == null || provider.isBlank()) return false;
        Map<String, Object> map =
                (Map<String, Object>)
                        binder.bind("tela.fati.providers", Map.class).orElse(Map.of());
        return ProviderSpec.findKey(map, provider) != null;
    }
}
