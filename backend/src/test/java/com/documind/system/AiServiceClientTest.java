package com.documind.system;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class AiServiceClientTest {
    private final RestClient.Builder builder = RestClient.builder().baseUrl("http://ai");
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final AiServiceClient client = new AiServiceClient(builder);

    @Test
    void readyOnSuccess() {
        server.expect(requestTo("http://ai/health/ready")).andRespond(withSuccess());
        assertThat(client.isReady()).isTrue();
    }

    @Test
    void notReadyOn503() {
        server.expect(requestTo("http://ai/health/ready")).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        assertThat(client.isReady()).isFalse();
    }
}
