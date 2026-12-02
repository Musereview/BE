package com.mr.domain.mentor.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class PromptInjectionFixtureTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void rawResultJson_followsProductionAnalysisResultContract() throws Exception {
        JsonNode rawResult = objectMapper.readTree(MentorPromptInjectionEvalTest.rawResultJson(objectMapper));

        assertThat(rawResult.path("meta").isObject()).isTrue();
        assertThat(rawResult.path("scores").path("final_score").isNumber()).isTrue();
        assertThat(rawResult.path("scores").path("domains").isObject()).isTrue();
        assertThat(rawResult.path("summary").asText()).isNotBlank();
    }
}
