package com.documind.system;

import com.documind.common.RequestIdFilter;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

@Component
public class AiServiceClient {
    private static final Logger log = LoggerFactory.getLogger(AiServiceClient.class);
    private final RestClient client;

    @Autowired
    AiServiceClient(@Value("${documind.ai-service.url}") String baseUrl) {
        this(RestClient.builder().requestFactory(timeouts()).baseUrl(baseUrl));
    }

    AiServiceClient(RestClient.Builder builder) {
        this.client = builder.build();
    }

    private static SimpleClientHttpRequestFactory timeouts() {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(2));
        factory.setReadTimeout(Duration.ofSeconds(5));
        return factory;
    }

    public boolean isReady() {
        try {
            var request = client.get().uri("/health/ready");
            String requestId = MDC.get(RequestIdFilter.MDC_KEY);
            if (requestId != null) {
                request.header(RequestIdFilter.HEADER, requestId);
            }
            request.retrieve().toBodilessEntity();
            return true;
        } catch (RestClientException ex) {
            log.warn("AI service is not ready: {}", ex.getMessage());
            return false;
        }
    }
}
