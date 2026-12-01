package com.mr.global.client.gemini;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mr.global.config.GeminiProperties;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseActions;
import org.springframework.test.web.client.ResponseCreator;
import org.springframework.web.client.RestClient;

class GeminiStreamingClientTest {

    private static final String BASE_URL = "https://generativelanguage.googleapis.com";
    private static final String STREAM_URL =
            BASE_URL + "/v1beta/models/gemini-3-flash-preview:streamGenerateContent?alt=sse";

    private MockRestServiceServer server;
    private GeminiStreamingClient client;

    @BeforeEach
    void setUp() {
        GeminiProperties properties = new GeminiProperties(
                BASE_URL,
                "test-key",
                "gemini-3-flash-preview",
                Duration.ofSeconds(5),
                Duration.ofSeconds(60)
        );
        RestClient.Builder builder = RestClient.builder().baseUrl(BASE_URL);
        server = MockRestServiceServer.bindTo(builder).build();
        client = new GeminiStreamingClient(builder.build(), properties, new ObjectMapper());
    }

    @Test
    void stream_forwardsIncrementalChunksAndReturnsCombinedAnswer() {
        expectStream()
                .andExpect(header("x-goog-api-key", "test-key"))
                .andExpect(jsonPath("$.generationConfig.temperature").value(0.3))
                .andExpect(jsonPath("$.generationConfig.maxOutputTokens").value(2048))
                .andExpect(jsonPath("$.generationConfig.thinkingConfig.thinkingLevel").value("low"))
                .andRespond(sse("""
                        data: {"candidates":[{"content":{"parts":[{"text":"첫 문장. "}]}}]}

                        data: {"candidates":[{"content":{"parts":[{"text":"둘째 문장."}]},"finishReason":"STOP"}]}

                        """));
        List<String> chunks = new ArrayList<>();

        String answer = client.stream("system", "prompt", chunks::add);

        assertThat(chunks).containsExactly("첫 문장. ", "둘째 문장.");
        assertThat(answer).isEqualTo("첫 문장. 둘째 문장.");
        server.verify();
    }

    @Test
    void stream_ignoresEmptyDataAndDoneMarker() {
        expectStream().andRespond(sse("""
                data:

                data: {"candidates":[{"content":{"parts":[{"text":"answer"}]},"finishReason":"STOP"}]}

                data: [DONE]

                """));
        List<String> chunks = new ArrayList<>();

        String answer = client.stream("system", "prompt", chunks::add);

        assertThat(chunks).containsExactly("answer");
        assertThat(answer).isEqualTo("answer");
        server.verify();
    }

    @Test
    void stream_stopFollowedByUsageOnlyEvent_returnsAnswer() {
        expectStream().andRespond(sse("""
                data: {"candidates":[{"content":{"parts":[{"text":"answer"}]},"finishReason":"STOP"}]}

                data: {"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":3}}

                """));

        String answer = client.stream("system", "prompt", chunk -> { });

        assertThat(answer).isEqualTo("answer");
        server.verify();
    }

    @Test
    void stream_nonSuccessfulResponse_throwsException() {
        expectStream().andRespond(withStatus(HttpStatus.BAD_GATEWAY));

        assertThatThrownBy(() -> client.stream("system", "prompt", chunk -> { }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("502 BAD_GATEWAY");
        server.verify();
    }

    @Test
    void stream_stopWithoutText_throwsEmptyAnswerException() {
        expectStream().andRespond(sse("""
                data: {"candidates":[{"finishReason":"STOP"}]}

                """));

        assertThatThrownBy(() -> client.stream("system", "prompt", chunk -> { }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Gemini returned an empty answer.");
        server.verify();
    }

    @Test
    void stream_maxTokens_throwsAfterForwardingEarlierChunks() {
        expectStream().andRespond(sse("""
                data: {"candidates":[{"content":{"parts":[{"text":"잘린 "}]}}]}

                data: {"candidates":[{"content":{"parts":[{"text":"답"}]},"finishReason":"MAX_TOKENS"}],"usageMetadata":{"promptTokenCount":16749,"candidatesTokenCount":41,"thoughtsTokenCount":979}}

                """));
        List<String> chunks = new ArrayList<>();

        assertThatThrownBy(() -> client.stream("system", "prompt", chunks::add))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("finishReason=MAX_TOKENS")
                .hasMessageContaining("promptTokens=16749")
                .hasMessageContaining("thoughtsTokens=979")
                .hasMessageContaining("candidatesTokens=41")
                .hasMessageNotContaining("잘린");
        assertThat(chunks).containsExactly("잘린 ");
        server.verify();
    }

    @Test
    void stream_maxTokensWithoutUsage_reportsUnknownTokenCounts() {
        expectStream().andRespond(sse("""
                data: {"candidates":[{"finishReason":"MAX_TOKENS"}]}

                """));

        assertThatThrownBy(() -> client.stream("system", "prompt", chunk -> { }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("finishReason=MAX_TOKENS")
                .hasMessageContaining("thoughtsTokens=unknown");
        server.verify();
    }

    @Test
    void stream_safetyFinish_doesNotForwardTextOfBlockedEvent() {
        expectStream().andRespond(sse("""
                data: {"candidates":[{"content":{"parts":[{"text":"blocked"}]},"finishReason":"SAFETY"}]}

                """));
        List<String> chunks = new ArrayList<>();

        assertThatThrownBy(() -> client.stream("system", "prompt", chunks::add))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("finishReason=SAFETY")
                .hasMessageNotContaining("empty answer");
        assertThat(chunks).isEmpty();
        server.verify();
    }

    @Test
    void stream_endsWithoutFinishReason_throwsException() {
        expectStream().andRespond(sse("""
                data: {"candidates":[{"content":{"parts":[{"text":"answer"}]}}]}

                """));

        assertThatThrownBy(() -> client.stream("system", "prompt", chunk -> { }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("finishReason=null");
        server.verify();
    }

    @Test
    void stream_abnormalFinishIsNotOverriddenByLaterStop() {
        expectStream().andRespond(sse("""
                data: {"candidates":[{"content":{"parts":[{"text":"a"}]},"finishReason":"MAX_TOKENS"}]}

                data: {"candidates":[{"content":{"parts":[{"text":"b"}]},"finishReason":"STOP"}]}

                """));
        List<String> chunks = new ArrayList<>();

        assertThatThrownBy(() -> client.stream("system", "prompt", chunks::add))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("finishReason=MAX_TOKENS");
        assertThat(chunks).isEmpty();
        server.verify();
    }

    @Test
    void stream_malformedData_throwsException() {
        expectStream().andRespond(sse("""
                data: not-json

                """));

        assertThatThrownBy(() -> client.stream("system", "prompt", chunk -> { }))
                .hasMessageContaining("Unrecognized token");
        server.verify();
    }

    private ResponseActions expectStream() {
        return server.expect(requestTo(STREAM_URL));
    }

    private ResponseCreator sse(String body) {
        return withSuccess(body, MediaType.TEXT_EVENT_STREAM);
    }
}
