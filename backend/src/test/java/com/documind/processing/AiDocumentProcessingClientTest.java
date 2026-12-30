package com.documind.processing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class AiDocumentProcessingClientTest {
    private static final String TOKEN = "s".repeat(40);
    private static final String SHA = "a".repeat(64);

    private HttpServer server;
    private AiDocumentProcessingClient client;
    private AtomicReference<String> seenToken;
    private AtomicReference<String> seenRequestId;
    private AtomicReference<String> seenBody;
    private AtomicInteger nextStatus;
    private AtomicReference<String> nextResponse;

    @BeforeEach
    void setUp() throws IOException {
        seenToken = new AtomicReference<>();
        seenRequestId = new AtomicReference<>();
        seenBody = new AtomicReference<>();
        nextStatus = new AtomicInteger(200);
        nextResponse = new AtomicReference<>("");

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/documents/process", ex -> {
            seenToken.set(ex.getRequestHeaders().getFirst("X-Internal-Token"));
            seenRequestId.set(ex.getRequestHeaders().getFirst("X-Request-ID"));
            seenBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = nextResponse.get().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(nextStatus.get(), resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        server.start();

        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        AiServiceProcessingProperties props = new AiServiceProcessingProperties(
                baseUrl, TOKEN, Duration.ofSeconds(2), Duration.ofSeconds(5), 2048);
        client = new AiDocumentProcessingClient(props, new ObjectMapper());
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private AiDocumentProcessingClient.ProcessCallRequest sampleReq(UUID docId, long fence) {
        byte[] content = "hello documind".getBytes(StandardCharsets.UTF_8);
        return new AiDocumentProcessingClient.ProcessCallRequest(
                docId,
                UUID.randomUUID(),
                "notes.txt",
                "text/plain",
                content.length,
                SHA,
                fence,
                UUID.randomUUID(),
                "req-4d-test",
                () -> new ByteArrayInputStream(content));
    }

    @Test
    void sendsAuthAndRequestIdHeadersAndParsesValidPersistedSummary() {
        UUID docId = UUID.randomUUID();
        nextStatus.set(200);
        nextResponse.set("""
                {
                  "documentId": "%s",
                  "status": "PERSISTED",
                  "pageCount": 3,
                  "chunkCount": 5,
                  "totalTokens": 700,
                  "embeddingModel": "sentence-transformers/all-MiniLM-L6-v2",
                  "embeddingDimension": 384,
                  "fencingToken": 12,
                  "sha256": "%s",
                  "idempotentReplay": false,
                  "processingMs": 123
                }
                """.formatted(docId, SHA));

        var req = sampleReq(docId, 12L);
        var resp = client.sendProcessRequest(req).join();
        var result = client.interpretResponse(req, resp);

        assertThat(seenToken.get()).isEqualTo(TOKEN);
        assertThat(seenRequestId.get()).isEqualTo("req-4d-test");
        assertThat(seenBody.get()).contains("hello documind").contains("fencing_token");
        assertThat(result).isInstanceOf(AiProcessingResult.Success.class);
        assertThat(((AiProcessingResult.Success) result).summary().pageCount()).isEqualTo(3);
    }

    @Test
    void classifiesAuthStaleModelConflictNotFoundValidationAndRetryableErrors() {
        UUID docId = UUID.randomUUID();
        var req = sampleReq(docId, 12L);

        nextStatus.set(401);
        nextResponse.set("{\"code\":\"INVALID_INTERNAL_TOKEN\",\"detail\":\"secret\"}");
        var r401 = (AiProcessingResult.Failure) client.interpretResponse(req, client.sendProcessRequest(req).join());
        assertThat(r401.category()).isEqualTo(AiProcessingResult.FailureCategory.NON_RETRYABLE);
        assertThat(r401.errorCode()).isEqualTo(ProcessingErrorCodes.AI_AUTH_ERROR);

        nextStatus.set(409);
        nextResponse.set("{\"code\":\"STALE_FENCING_TOKEN\"}");
        var rStale = (AiProcessingResult.Failure) client.interpretResponse(req, client.sendProcessRequest(req).join());
        assertThat(rStale.category()).isEqualTo(AiProcessingResult.FailureCategory.STALE_FENCE);

        nextStatus.set(409);
        nextResponse.set("{\"code\":\"INGESTION_MODEL_CONFLICT\"}");
        var rModel = (AiProcessingResult.Failure) client.interpretResponse(req, client.sendProcessRequest(req).join());
        assertThat(rModel.category()).isEqualTo(AiProcessingResult.FailureCategory.NON_RETRYABLE);
        assertThat(rModel.errorCode()).isEqualTo(ProcessingErrorCodes.INGESTION_MODEL_CONFLICT);

        nextStatus.set(404);
        nextResponse.set("{\"code\":\"DOCUMENT_NOT_FOUND\"}");
        var r404 = (AiProcessingResult.Failure) client.interpretResponse(req, client.sendProcessRequest(req).join());
        assertThat(r404.category()).isEqualTo(AiProcessingResult.FailureCategory.NOT_FOUND);
        assertThat(r404.errorCode()).isEqualTo("DOCUMENT_NOT_FOUND");

        // Unexpected 404 responses (wrong route, proxy error, missing/other code) must be RETRYABLE service errors.
        for (String unexpected404Body : new String[] {
            "{\"detail\":\"Not Found\"}",
            "",
            "<html><body>404 Not Found</body></html>",
            "{\"code\":\"ROUTE_NOT_FOUND\"}"
        }) {
            nextStatus.set(404);
            nextResponse.set(unexpected404Body);
            var rUnexpected = (AiProcessingResult.Failure) client.interpretResponse(req, client.sendProcessRequest(req).join());
            assertThat(rUnexpected.category()).isEqualTo(AiProcessingResult.FailureCategory.RETRYABLE);
            assertThat(rUnexpected.httpStatus()).isEqualTo(404);
            assertThat(rUnexpected.errorCode()).isEqualTo(ProcessingErrorCodes.AI_SERVICE_ERROR);
        }

        nextStatus.set(422);
        nextResponse.set("{\"code\":\"CORRUPT_DOCUMENT\"}");
        var r422 = (AiProcessingResult.Failure) client.interpretResponse(req, client.sendProcessRequest(req).join());
        assertThat(r422.category()).isEqualTo(AiProcessingResult.FailureCategory.NON_RETRYABLE);
        assertThat(r422.errorCode()).isEqualTo(ProcessingErrorCodes.CORRUPT_DOCUMENT);

        nextStatus.set(503);
        nextResponse.set("{\"code\":\"SERVICE_BUSY\"}");
        var r503 = (AiProcessingResult.Failure) client.interpretResponse(req, client.sendProcessRequest(req).join());
        assertThat(r503.category()).isEqualTo(AiProcessingResult.FailureCategory.RETRYABLE);
    }

    @Test
    void rejectsOversizedResponseBodyAndMismatchedPersistedSummary() {
        UUID docId = UUID.randomUUID();
        var req = sampleReq(docId, 12L);

        nextStatus.set(200);
        nextResponse.set("{\"documentId\":\"" + docId + "\",\"status\":\"PERSISTED\",\"fencingToken\":999,\"embeddingDimension\":384,\"sha256\":\"" + SHA + "\",\"chunkCount\":1,\"totalTokens\":1,\"embeddingModel\":\"m\"}");
        var mismatch = (AiProcessingResult.Failure) client.interpretResponse(req, client.sendProcessRequest(req).join());
        assertThat(mismatch.category()).isEqualTo(AiProcessingResult.FailureCategory.RETRYABLE);
        assertThat(mismatch.errorCode()).isEqualTo(ProcessingErrorCodes.INVALID_AI_RESPONSE);

        nextResponse.set("x".repeat(4096));
        assertThatThrownBy(() -> client.sendProcessRequest(req).join())
                .hasRootCauseMessage("AI response exceeded maximum allowed bytes.");
    }
}

