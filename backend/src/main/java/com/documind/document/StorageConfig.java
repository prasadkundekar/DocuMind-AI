package com.documind.document;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(StorageProperties.class)
public class StorageConfig {
    @Bean
    DocumentStorage documentStorage(StorageProperties properties) {
        return new LocalDocumentStorage(properties);
    }

    @Bean
    DocumentContentValidator documentContentValidator() {
        return new DocumentContentValidator();
    }
}

