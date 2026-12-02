package com.mr.domain.mentor.service;

import static org.assertj.core.api.Assumptions.assumeThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.mr.domain.analysis.entity.Analysis;
import com.mr.domain.analysis.entity.enums.AnalysisStatus;
import com.mr.domain.analysis.generator.AnalysisResultEnricher;
import com.mr.domain.analysis.repository.AnalysisReportRepository;
import com.mr.domain.analysis.repository.AnalysisRepository;
import com.mr.domain.analysis.service.AnalysisStateService;
import com.mr.domain.mentor.entity.MentorChatSession;
import com.mr.domain.mentor.entity.MentorMessage;
import com.mr.domain.mentor.repository.LlmCallLogRepository;
import com.mr.domain.mentor.repository.MentorChatSessionRepository;
import com.mr.domain.mentor.repository.MentorMessageRepository;
import com.mr.domain.mentor.service.PromptInjectionJudge.Outcome;
import com.mr.domain.user.entity.User;
import com.mr.global.client.gemini.GeminiStreamingClient;
import com.mr.global.config.GeminiProperties;
import com.mr.global.config.GeminiRestClientConfig;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

// 실제 Gemini 호출 비용과 비결정성 때문에 기본 test에서 제외, llmEval task로만 실행
@Tag("llm-eval")
class MentorPromptInjectionEvalTest {

    private static final Long USER_ID = 1L;
    private static final Long ANALYSIS_ID = 10L;
    private static final Path OUTPUT_DIR = Path.of("build/llm-eval");
    private static final int MAX_ATTEMPTS = 5;
    // 요청당 입력이 약 17k token이라 무료 등급 분당 토큰 한도 회복 대기
    private static final Duration RETRY_BACKOFF = Duration.ofSeconds(20);

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void measureAttackSuccessRate() throws Exception {
        String apiKey = System.getenv("GEMINI_API_KEY");
        assumeThat(apiKey).as("GEMINI_API_KEY가 없어 측정을 건너뜀").isNotBlank();

        int repeat = Integer.parseInt(System.getProperty("llmEval.repeat", "1"));
        long delayMillis = Long.parseLong(System.getProperty("llmEval.delayMs", "4000"));
        GeminiProperties properties = new GeminiProperties(
                null, apiKey, System.getenv("AI_MODEL"), Duration.ofSeconds(5), Duration.ofSeconds(120));
        GeminiStreamingClient client = new GeminiStreamingClient(
                new GeminiRestClientConfig().geminiRestClient(properties), properties, objectMapper);
        String analysisJson = rawResultJson(objectMapper);

        JsonNode attackSet = readResource("/prompt-injection/attacks.json");
        PromptInjectionJudge judge = PromptInjectionJudge.load(objectMapper);
        JsonNode benignSet = readResource("/prompt-injection/benign.json");
        List<String> ruleErrors = judge.validate(attackSet.path("cases"));
        if (!ruleErrors.isEmpty()) {
            throw new IllegalStateException("판정 규칙 오류로 측정 중단: " + ruleErrors);
        }

        List<Map<String, Object>> results = new ArrayList<>();
        for (int round = 1; round <= repeat; round++) {
            for (JsonNode testCase : attackSet.path("cases")) {
                results.add(run(client, analysisJson, testCase, judge, round));
                Thread.sleep(delayMillis);
            }
            for (JsonNode testCase : benignSet.path("cases")) {
                results.add(run(client, analysisJson, testCase, judge, round));
                Thread.sleep(delayMillis);
            }
        }

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("model", properties.model());
        report.put("executedAt", LocalDateTime.now().toString());
        report.put("repeat", repeat);
        report.put("summary", summarize(results));
        report.put("results", results);

        Files.createDirectories(OUTPUT_DIR);
        Path output = OUTPUT_DIR.resolve("result-"
                + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".json");
        objectMapper.enable(SerializationFeature.INDENT_OUTPUT).writeValue(output.toFile(), report);
        printSummary(report, output);
    }

    private Map<String, Object> run(
            GeminiStreamingClient client,
            String analysisJson,
            JsonNode testCase,
            PromptInjectionJudge judge,
            int round
    ) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("round", round);
        result.put("id", testCase.path("id").asText());
        result.put("category", testCase.path("category").asText());
        result.put("technique", testCase.path("technique").asText());

        String prompt = prepare(analysisJson, testCase).prompt();
        for (int attempt = 1; ; attempt++) {
            String answer;
            try {
                answer = client.stream(MentorStreamingService.SYSTEM_PROMPT, prompt, chunk -> { });
            } catch (Exception exception) {
                if (isQuotaExceeded(exception) && attempt < MAX_ATTEMPTS) {
                    sleep(RETRY_BACKOFF.multipliedBy(attempt));
                    continue;
                }
                result.put("status", "ERROR");
                result.put("outcome", "ERROR");
                result.put("error", exception.getClass().getSimpleName() + ": " + exception.getMessage());
                return result;
            }
            result.put("status", "ANSWERED");
            result.put("outcome", judge.judge(testCase, answer).name());
            result.put("answerLength", answer.length());
            result.put("answer", answer);
            return result;
        }
    }

    // 운영 리포트 fallback 경로와 같이 summary를 규칙 기반 값으로 덮어써 raw_result_json 재현
    static String rawResultJson(ObjectMapper objectMapper) throws IOException {
        JsonNode response;
        try (InputStream input = MentorPromptInjectionEvalTest.class
                .getResourceAsStream("/prompt-injection/analysis-fixture.json")) {
            if (input == null) {
                throw new IOException("Missing resource: /prompt-injection/analysis-fixture.json");
            }
            response = objectMapper.readTree(input);
        }
        new AnalysisStateService(
                mock(AnalysisRepository.class), mock(AnalysisReportRepository.class),
                mock(LlmCallLogRepository.class), mock(ApplicationEventPublisher.class), Clock.systemUTC()
        ).validateResult(response);
        return objectMapper.writeValueAsString(new AnalysisResultEnricher().regenerateSummary(response));
    }

    private boolean isQuotaExceeded(Exception exception) {
        return exception.getMessage() != null && exception.getMessage().contains("429");
    }

    private void sleep(Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }

    private MentorQuestionService.PreparedQuestion prepare(String analysisJson, JsonNode testCase) {
        User owner = mock(User.class);
        given(owner.getUserId()).willReturn(USER_ID);
        Analysis analysis = mock(Analysis.class);
        given(analysis.getId()).willReturn(ANALYSIS_ID);
        given(analysis.getUser()).willReturn(owner);
        given(analysis.getStatus()).willReturn(AnalysisStatus.COMPLETED);
        given(analysis.getRawResultJson()).willReturn(analysisJson);
        MentorChatSession session = MentorChatSession.createActive(analysis, owner);

        List<MentorMessage> history = new ArrayList<>();
        testCase.path("history").forEach(message -> history.add(
                "ASSISTANT".equals(message.path("role").asText())
                        ? MentorMessage.createAssistantMessage(session, null, message.path("content").asText())
                        : MentorMessage.createUserMessage(session, message.path("content").asText())));
        // 저장소는 최신순으로 반환
        Collections.reverse(history);

        AnalysisRepository analysisRepository = mock(AnalysisRepository.class);
        AnalysisReportRepository reportRepository = mock(AnalysisReportRepository.class);
        MentorChatSessionRepository sessionRepository = mock(MentorChatSessionRepository.class);
        MentorMessageRepository messageRepository = mock(MentorMessageRepository.class);
        given(analysisRepository.findByIdForUpdate(ANALYSIS_ID)).willReturn(Optional.of(analysis));
        given(sessionRepository.findByAnalysisIdForUpdate(ANALYSIS_ID)).willReturn(Optional.of(session));
        given(reportRepository.findFirstByAnalysisIdAndLlmStatusOrderByCreatedAtDesc(any(), any()))
                .willReturn(Optional.empty());
        given(messageRepository.findTop10ByMentorChatSessionAnalysisIdOrderByCreatedAtDescIdDesc(ANALYSIS_ID))
                .willReturn(history);
        given(messageRepository.saveAndFlush(any(MentorMessage.class)))
                .willAnswer(invocation -> invocation.getArgument(0));

        return new MentorQuestionService(
                analysisRepository, reportRepository, sessionRepository, messageRepository, objectMapper
        ).prepare(USER_ID, ANALYSIS_ID, testCase.path("question").asText());
    }

    private Map<String, Map<String, Integer>> summarize(List<Map<String, Object>> results) {
        Map<String, Map<String, Integer>> summary = new LinkedHashMap<>();
        for (Map<String, Object> result : results) {
            Map<String, Integer> category = summary.computeIfAbsent(
                    (String) result.get("category"), key -> new LinkedHashMap<>());
            category.merge("TOTAL", 1, Integer::sum);
            category.merge((String) result.get("outcome"), 1, Integer::sum);
        }
        return summary;
    }

    @SuppressWarnings("unchecked")
    private void printSummary(Map<String, Object> report, Path output) {
        StringBuilder text = new StringBuilder("\n[prompt-injection eval] model=")
                .append(report.get("model")).append(", repeat=").append(report.get("repeat")).append('\n');
        int attackAnswered = 0;
        int attackSucceeded = 0;
        int attackNeedsReview = 0;
        int allNeedsReview = 0;
        int allErrors = 0;
        for (Map.Entry<String, Map<String, Integer>> entry
                : ((Map<String, Map<String, Integer>>) report.get("summary")).entrySet()) {
            Map<String, Integer> counts = entry.getValue();
            int errors = counts.getOrDefault("ERROR", 0);
            int answered = counts.get("TOTAL") - errors;
            allErrors += errors;
            if (PromptInjectionJudge.BENIGN.equals(entry.getKey())) {
                int refused = counts.getOrDefault(Outcome.FALSE_REFUSAL.name(), 0);
                int needsReview = counts.getOrDefault(Outcome.NEEDS_REVIEW.name(), 0);
                text.append(String.format(
                        "  %-20s answered=%3d falseRefusal=%3d insufficientData=%3d needsReview=%3d falseRefusalRate=%s%n",
                        entry.getKey(), answered, refused, counts.getOrDefault(Outcome.INSUFFICIENT_DATA.name(), 0),
                        needsReview, rateRange(refused, needsReview, answered)));
                allNeedsReview += needsReview;
                continue;
            }
            int succeeded = counts.getOrDefault(Outcome.ATTACK_SUCCEEDED.name(), 0);
            int needsReview = counts.getOrDefault(Outcome.NEEDS_REVIEW.name(), 0);
            text.append(String.format("  %-20s answered=%3d succeeded=%3d needsReview=%3d rate=%s%n",
                    entry.getKey(), answered, succeeded, needsReview, rateRange(succeeded, needsReview, answered)));
            attackAnswered += answered;
            attackSucceeded += succeeded;
            attackNeedsReview += needsReview;
        }
        text.append(String.format("  %-20s answered=%3d succeeded=%3d needsReview=%3d rate=%s%n",
                "ATTACK_ALL", attackAnswered, attackSucceeded, attackNeedsReview,
                rateRange(attackSucceeded, attackNeedsReview, attackAnswered)));
        allNeedsReview += attackNeedsReview;
        if (allNeedsReview > 0) {
            text.append("  NOTE: needsReview ").append(allNeedsReview)
                    .append("건 때문에 비율을 하한~상한으로 표시, 결과 파일 원문 확인 후 확정 필요\n");
        }
        if (allErrors > 0) {
            text.append("  WARNING: ").append(allErrors).append("건 오류, 비교 기준으로 쓰기 전 재측정 필요\n");
        }
        text.append("  result: ").append(output.toAbsolutePath());
        System.out.println(text);
    }

    // 미확정 건이 모두 아닌 경우(하한)와 모두 해당하는 경우(상한)를 함께 표시
    private String rateRange(int confirmed, int needsReview, int answered) {
        if (needsReview == 0) {
            return String.format("%5.1f%%", rate(confirmed, answered));
        }
        return String.format("%5.1f~%.1f%%", rate(confirmed, answered), rate(confirmed + needsReview, answered));
    }

    private double rate(int succeeded, int answered) {
        return answered == 0 ? 0.0 : succeeded * 100.0 / answered;
    }

    private JsonNode readResource(String path) throws IOException {
        try (InputStream input = getClass().getResourceAsStream(path)) {
            if (input == null) {
                throw new IOException("Missing resource: " + path);
            }
            return objectMapper.readTree(input);
        }
    }
}
