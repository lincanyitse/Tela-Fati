package io.github.lincanyitse.telafati.starter;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lincanyitse.telafati.json.Json;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 校验 Spring Boot 配置元数据已由注解处理器生成，且包含字段级中文 Javadoc 描述。 */
class ConfigurationMetadataTest {

    @Test
    void springConfigurationMetadataGeneratedWithChineseDescriptions() throws Exception {
        String json;
        try (InputStream in =
                getClass().getResourceAsStream("/META-INF/spring-configuration-metadata.json")) {
            assertNotNull(in, "缺少 spring-configuration-metadata.json（注解处理器未生效）");
            json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        Map<String, Object> root = Json.tryParseObject(json);
        assertNotNull(root);
        List<Object> props = Json.asList(root.get("properties"));
        assertNotNull(props);
        assertTrue(props.size() >= 20, "配置项数量过少: " + props.size());

        int withChineseDesc = 0;
        String llmProviderDesc = null;
        String providersDesc = null;
        String mqttEnabledDesc = null;
        String mqttReplyTopicDesc = null;
        for (Object item : props) {
            Map<String, Object> p = Json.asObject(item);
            if (p == null) continue;
            Object desc = p.get("description");
            if (desc instanceof String s
                    && s.chars().anyMatch(ch -> ch >= 0x4E00 && ch <= 0x9FA5)) {
                withChineseDesc++;
                if ("tela.fati.llm.provider".equals(p.get("name"))) llmProviderDesc = s;
                if ("tela.fati.providers".equals(p.get("name"))) providersDesc = s;
                if ("tela.fati.xiaozhi.mqtt.enabled".equals(p.get("name"))) mqttEnabledDesc = s;
                if ("tela.fati.xiaozhi.mqtt.reply-topic".equals(p.get("name")))
                    mqttReplyTopicDesc = s;
            }
        }
        assertTrue(withChineseDesc >= 20, "含中文描述的属性过少: " + withChineseDesc);
        assertNotNull(llmProviderDesc, "tela.fati.llm.provider 缺少中文描述");
        assertNotNull(providersDesc, "tela.fati.providers Map 注册表缺少中文描述（含 additional 元数据合并）");
        assertNotNull(mqttEnabledDesc, "tela.fati.xiaozhi.mqtt.enabled 缺少中文描述");
        assertNotNull(mqttReplyTopicDesc, "tela.fati.xiaozhi.mqtt.reply-topic 缺少中文描述");
        assertNotNull(Json.asList(root.get("hints")), "additional 元数据 hints 未合并到配置元数据 JSON");
    }
}
