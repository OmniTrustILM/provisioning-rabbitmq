package com.otilm.provisioning.rabbitmq.config;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.security")
public record SecurityConfigProperties(boolean apiKeyEnabled, String apiKey, String apiKeyHeader,
        List<String> publicPaths) {
}
