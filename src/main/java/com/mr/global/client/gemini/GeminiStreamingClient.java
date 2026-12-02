package com.mr.global.client.gemini;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.mr.global.config.GeminiProperties;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
@RequiredArgsConstructor
public class GeminiStreamingClient {

    // thinking token 포함 상한
    private static final int MAX_OUTPUT_TOKENS = 2_048;
    // Gemini 3 Flash는 thinking을 끌 수 없어 기본값 high 대신 낮은 수준 지정
    private static final String THINKING_LEVEL = "low";
    private static final String FINISH_REASON_STOP = "STOP";

    private final RestClient geminiRestClient;
    private final GeminiProperties properties;
    private final ObjectMapper objectMapper;

    public String stream(String systemPrompt, String prompt, Consumer<String> chunkConsumer) {
        if (properties.apiKey() == null || properties.apiKey().isBlank()) {
            throw new IllegalStateException("Gemini API key is not configured.");
        }

        Map<String, Object> body = Map.of(
                "system_instruction", content(systemPrompt),
                "contents", List.of(Map.of(
                        "role", "user",
                        "parts", List.of(Map.of("text", prompt))
                )),
                "generationConfig", Map.of(
                        "temperature", 0.3,
                        "maxOutputTokens", MAX_OUTPUT_TOKENS,
                        "thinkingConfig", Map.of("thinkingLevel", THINKING_LEVEL)
                )
        );

        return geminiRestClient.post()
                .uri("/v1beta/models/{model}:streamGenerateContent?alt=sse", properties.model())
                .header("x-goog-api-key", properties.apiKey())
                .body(body)
                .exchange((request, response) -> {
                    if (!response.getStatusCode().is2xxSuccessful()) {
                        throw new IllegalStateException(
                                "Gemini streaming request failed: " + response.getStatusCode());
                    }
                    return readStream(response.getBody(), chunkConsumer);
                });
    }

    private String readStream(InputStream body, Consumer<String> chunkConsumer) throws IOException {
        StringBuilder answer = new StringBuilder();
        String finishReason = null;
        JsonNode usage = MissingNode.getInstance();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.startsWith("data:")) {
                    continue;
                }
                String payload = line.substring(5).trim();
                if (payload.isEmpty() || "[DONE]".equals(payload)) {
                    continue;
                }
                JsonNode event = objectMapper.readTree(payload);
                if (event.has("usageMetadata")) {
                    usage = event.path("usageMetadata");
                }
                String eventFinishReason = extractFinishReason(event);
                // 한 번 기록된 비정상 종료 사유는 뒤이은 STOP으로 덮어쓰지 않음
                if (eventFinishReason != null
                        && (finishReason == null || FINISH_REASON_STOP.equals(finishReason))) {
                    finishReason = eventFinishReason;
                }
                if (finishReason != null && !FINISH_REASON_STOP.equals(finishReason)) {
                    continue;
                }
                String chunk = extractText(event);
                if (!chunk.isEmpty()) {
                    answer.append(chunk);
                    chunkConsumer.accept(chunk);
                }
            }
        }

        if (!FINISH_REASON_STOP.equals(finishReason)) {
            throw new IllegalStateException(abnormalFinishMessage(finishReason, usage, answer.length()));
        }
        if (answer.isEmpty()) {
            throw new IllegalStateException("Gemini returned an empty answer.");
        }
        return answer.toString();
    }

    private Map<String, Object> content(String text) {
        return Map.of("parts", List.of(Map.of("text", text)));
    }

    private String extractText(JsonNode response) {
        JsonNode parts = response.path("candidates").path(0).path("content").path("parts");
        if (!parts.isArray()) {
            return "";
        }

        StringBuilder text = new StringBuilder();
        parts.forEach(part -> {
            if (part.path("text").isTextual()) {
                text.append(part.path("text").asText());
            }
        });
        return text.toString();
    }

    private String extractFinishReason(JsonNode response) {
        JsonNode finishReason = response.path("candidates").path(0).path("finishReason");
        if (!finishReason.isTextual() || finishReason.asText().isBlank()) {
            return null;
        }
        return finishReason.asText();
    }

    private String abnormalFinishMessage(String finishReason, JsonNode usage, int forwardedLength) {
        return "Gemini stream finished abnormally. finishReason=" + finishReason
                + ", promptTokens=" + tokenCount(usage, "promptTokenCount")
                + ", thoughtsTokens=" + tokenCount(usage, "thoughtsTokenCount")
                + ", candidatesTokens=" + tokenCount(usage, "candidatesTokenCount")
                + ", forwardedLength=" + forwardedLength;
    }

    private String tokenCount(JsonNode usage, String field) {
        JsonNode count = usage.path(field);
        return count.canConvertToInt() ? String.valueOf(count.intValue()) : "unknown";
    }
}
