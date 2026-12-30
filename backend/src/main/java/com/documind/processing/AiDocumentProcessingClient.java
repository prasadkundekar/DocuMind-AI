package com.documind.processing;

import com.documind.common.RequestIdFilter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Private HTTP client streaming document uploads to FastAPI {@code /internal/v1/documents/process}.
 * Uses JDK 21 {@link HttpClient} with {@link HttpClient.Redirect#NEVER}, exact Content-Length,
 * bounded response reads, and cancellable {@link CompletableFuture}. Never logs the internal token.
 */
public class AiDocumentProcessingClient {
    private static final Logger log = LoggerFactory.getLogger(AiDocumentProcessingClient.class);
    static final String INTERNAL_TOKEN_HEADER = "X-Internal-Token";
    static final String PROCESS_PATH = "/internal/v1/documents/process";
    static final int EXPECTED_EMBEDDING_DIMENSION = 384;

    private final HttpClient httpClient;
    private final URI processUri;
    private final String internalToken;
    private final java.time.Duration requestTimeout;
    private final int maxResponseBytes;
    private final ObjectMapper objectMapper;

    public AiDocumentProcessingClient(AiServiceProcessingProperties properties, ObjectMapper objectMapper) {
        Objects.requireNonNull(properties, "properties must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        String base = properties.url().endsWith("/")
                ? properties.url().substring(0, properties.url().length() - 1)
                : properties.url();
        this.processUri = URI.create(base + PROCESS_PATH);
        this.internalToken = properties.internalToken();
        this.requestTimeout = properties.processTimeout();
        this.maxResponseBytes = properties.maxResponseBytes();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(properties.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public record ProcessCallRequest(
            UUID documentId,
            UUID ownerId,
            String filename,
            String mediaType,
            long sizeBytes,
            String sha256,
            long fencingToken,
            UUID leaseToken,
            String requestId,
            Supplier<InputStream> contentStreamSupplier) {}

    public CompletableFuture<HttpResponse<String>> sendProcessRequest(ProcessCallRequest req) {
        String boundary = "DocuMind-" + UUID.randomUUID().toString().replace("-", "");
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("document_id", req.documentId().toString());
        fields.put("owner_id", req.ownerId().toString());
        fields.put("filename", req.filename());
        fields.put("media_type", req.mediaType());
        fields.put("sha256", req.sha256());
        fields.put("fencing_token", Long.toString(req.fencingToken()));
        fields.put("lease_token", req.leaseToken().toString());

        MultipartBodyPublisher publisher = new MultipartBodyPublisher(
                boundary,
                fields,
                "file",
                req.filename(),
                req.mediaType(),
                req.sizeBytes(),
                req.contentStreamSupplier());

        HttpRequest httpRequest = HttpRequest.newBuilder(processUri)
                .timeout(requestTimeout)
                .header("Content-Type", publisher.contentType())
                .header(INTERNAL_TOKEN_HEADER, internalToken)
                .header(RequestIdFilter.HEADER, req.requestId())
                .POST(publisher)
                .build();

        return httpClient.sendAsync(httpRequest, boundedStringBodyHandler(maxResponseBytes));
    }

    public AiProcessingResult interpretResponse(ProcessCallRequest req, HttpResponse<String> response) {
        int status = response.statusCode();
        String body = response.body() == null ? "" : response.body();

        if (status == 200) {
            return parseSuccess(req, body);
        }

        String code = extractErrorCode(body);
        return switch (status) {
            case 401 -> {
                log.error(
                        "AI service rejected internal authentication token (status=401, code={}, documentId={})",
                        code,
                        req.documentId());
                yield new AiProcessingResult.Failure(
                        AiProcessingResult.FailureCategory.NON_RETRYABLE,
                        401,
                        ProcessingErrorCodes.AI_AUTH_ERROR);
            }
            case 404 -> {
                if ("DOCUMENT_NOT_FOUND".equals(code)) {
                    yield new AiProcessingResult.Failure(
                            AiProcessingResult.FailureCategory.NOT_FOUND,
                            404,
                            "DOCUMENT_NOT_FOUND");
                }
                log.error(
                        "AI service returned unexpected HTTP 404 without DOCUMENT_NOT_FOUND code (documentId={}); treating as retryable service error",
                        req.documentId());
                yield new AiProcessingResult.Failure(
                        AiProcessingResult.FailureCategory.RETRYABLE,
                        404,
                        ProcessingErrorCodes.AI_SERVICE_ERROR);
            }
            case 409 -> {
                if ("STALE_FENCING_TOKEN".equals(code)) {
                    yield new AiProcessingResult.Failure(
                            AiProcessingResult.FailureCategory.STALE_FENCE,
                            409,
                            "STALE_FENCING_TOKEN");
                }
                if (ProcessingErrorCodes.INGESTION_MODEL_CONFLICT.equals(code)) {
                    log.error(
                            "AI service reported ingestion model conflict (documentId={}, fencingToken={})",
                            req.documentId(),
                            req.fencingToken());
                    yield new AiProcessingResult.Failure(
                            AiProcessingResult.FailureCategory.NON_RETRYABLE,
                            409,
                            ProcessingErrorCodes.INGESTION_MODEL_CONFLICT);
                }
                yield new AiProcessingResult.Failure(
                        AiProcessingResult.FailureCategory.RETRYABLE,
                        409,
                        ProcessingErrorCodes.AI_SERVICE_ERROR);
            }
            case 400, 413, 415, 422 -> {
                String safeCode = ProcessingErrorCodes.isNonRetryable(code)
                        ? code
                        : switch (status) {
                            case 413 -> ProcessingErrorCodes.DOCUMENT_TOO_LARGE;
                            case 415 -> ProcessingErrorCodes.UNSUPPORTED_MEDIA_TYPE;
                            case 400 -> ProcessingErrorCodes.INVALID_REQUEST;
                            default -> ProcessingErrorCodes.CORRUPT_DOCUMENT;
                        };
                yield new AiProcessingResult.Failure(
                        AiProcessingResult.FailureCategory.NON_RETRYABLE, status, safeCode);
            }
            default -> new AiProcessingResult.Failure(
                    AiProcessingResult.FailureCategory.RETRYABLE,
                    status,
                    ProcessingErrorCodes.AI_SERVICE_ERROR);
        };
    }

    public AiProcessingResult interpretException(Throwable error) {
        Throwable root = unwrap(error);
        if (root instanceof CancellationException) {
            return new AiProcessingResult.Cancelled();
        }
        return new AiProcessingResult.Failure(
                AiProcessingResult.FailureCategory.RETRYABLE,
                0,
                ProcessingErrorCodes.AI_SERVICE_ERROR);
    }

    private AiProcessingResult parseSuccess(ProcessCallRequest req, String body) {
        try {
            JsonNode root = objectMapper.readTree(body);
            if (root == null || !root.isObject()) {
                return invalidAiResponse();
            }
            String docId = textOrNull(root, "documentId");
            String status = textOrNull(root, "status");
            Integer pageCount = root.has("pageCount") && !root.get("pageCount").isNull()
                    ? root.get("pageCount").asInt()
                    : null;
            int chunkCount = intOrZero(root, "chunkCount");
            int totalTokens = intOrZero(root, "totalTokens");
            String embeddingModel = textOrNull(root, "embeddingModel");
            int embeddingDim = intOrZero(root, "embeddingDimension");
            long fencingToken = longOrZero(root, "fencingToken");
            String sha256 = textOrNull(root, "sha256");
            boolean idempotentReplay = root.has("idempotentReplay") && root.get("idempotentReplay").asBoolean();
            long processingMs = longOrZero(root, "processingMs");

            if (!"PERSISTED".equals(status)
                    || !req.documentId().toString().equals(docId)
                    || fencingToken != req.fencingToken()
                    || embeddingDim != EXPECTED_EMBEDDING_DIMENSION
                    || !req.sha256().equalsIgnoreCase(sha256 == null ? "" : sha256)
                    || chunkCount <= 0
                    || totalTokens <= 0
                    || embeddingModel == null
                    || embeddingModel.isBlank()
                    || (pageCount != null && pageCount <= 0)) {
                log.warn("AI service returned mismatched PERSISTED summary for documentId={}", req.documentId());
                return invalidAiResponse();
            }

            return new AiProcessingResult.Success(new AiProcessingResult.PersistedSummary(
                    docId,
                    status,
                    pageCount,
                    chunkCount,
                    totalTokens,
                    embeddingModel,
                    embeddingDim,
                    fencingToken,
                    sha256,
                    idempotentReplay,
                    processingMs));
        } catch (RuntimeException ex) {
            log.warn("Failed to parse AI service PERSISTED summary for documentId={}", req.documentId());
            return invalidAiResponse();
        }
    }

    private String extractErrorCode(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(body);
            return textOrNull(root, "code");
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static AiProcessingResult.Failure invalidAiResponse() {
        return new AiProcessingResult.Failure(
                AiProcessingResult.FailureCategory.RETRYABLE,
                200,
                ProcessingErrorCodes.INVALID_AI_RESPONSE);
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || !node.has(field) || node.get(field).isNull() || !node.get(field).isString()) {
            return null;
        }
        return node.get(field).asString();
    }

    private static int intOrZero(JsonNode node, String field) {
        return (node != null && node.has(field) && node.get(field).isNumber()) ? node.get(field).asInt() : 0;
    }

    private static long longOrZero(JsonNode node, String field) {
        return (node != null && node.has(field) && node.get(field).isNumber()) ? node.get(field).asLong() : 0L;
    }

    private static Throwable unwrap(Throwable error) {
        Throwable cur = error;
        while (cur.getCause() != null && cur instanceof java.util.concurrent.CompletionException) {
            cur = cur.getCause();
        }
        return cur;
    }

    static HttpResponse.BodyHandler<String> boundedStringBodyHandler(int maxBytes) {
        return responseInfo -> new BoundedStringBodySubscriber(maxBytes);
    }

    private static final class BoundedStringBodySubscriber implements HttpResponse.BodySubscriber<String> {
        private final int maxBytes;
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private final CompletableFuture<String> result = new CompletableFuture<>();
        private Flow.Subscription subscription;

        BoundedStringBodySubscriber(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override
        public CompletionStage<String> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buf : buffers) {
                int remaining = buf.remaining();
                if (out.size() + remaining > maxBytes) {
                    subscription.cancel();
                    result.completeExceptionally(new IOException("AI response exceeded maximum allowed bytes."));
                    return;
                }
                byte[] chunk = new byte[remaining];
                buf.get(chunk);
                out.write(chunk, 0, chunk.length);
            }
        }

        @Override
        public void onError(Throwable throwable) {
            result.completeExceptionally(throwable);
        }

        @Override
        public void onComplete() {
            result.complete(out.toString(StandardCharsets.UTF_8));
        }
    }
}

