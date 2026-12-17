package com.mr.domain.analysis.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mr.domain.analysis.dto.req.AnalysisCreateRequestDTO;
import com.mr.domain.analysis.entity.Analysis;
import com.mr.domain.analysis.entity.enums.ReportGenerationType;
import com.mr.domain.analysis.factory.AnalysisRequestFactory;
import com.mr.domain.analysis.model.GeneratedAnalysisReport;
import com.mr.domain.analysis.model.LlmCallMetadata;
import com.mr.domain.analysis.repository.AnalysisReportRepository;
import com.mr.domain.analysis.repository.AnalysisRepository;
import com.mr.domain.backingtrack.entity.BackingTrack;
import com.mr.domain.backingtrack.entity.enums.AccessLevel;
import com.mr.domain.backingtrack.entity.enums.Level;
import com.mr.domain.backingtrack.entity.enums.ScaleType;
import com.mr.domain.backingtrack.repository.BackingTrackRepository;
import com.mr.domain.mentor.entity.enums.LlmCallStatus;
import com.mr.domain.mentor.repository.LlmCallLogRepository;
import com.mr.domain.playing.entity.MidiEventData;
import com.mr.domain.playing.entity.Playing;
import com.mr.domain.playing.entity.enums.MidiType;
import com.mr.domain.playing.repository.PlayingRepository;
import com.mr.domain.user.entity.User;
import com.mr.domain.user.repository.UserRepository;
import com.mr.global.file.s3.service.S3FileService;
import jakarta.persistence.EntityManager;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

@DataJpaTest(properties = "spring.flyway.enabled=false")
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class AnalysisPlayingUpdateTest {

    @Autowired
    private AnalysisRepository analysisRepository;

    @Autowired
    private AnalysisReportRepository analysisReportRepository;

    @Autowired
    private LlmCallLogRepository llmCallLogRepository;

    @Autowired
    private PlayingRepository playingRepository;

    @Autowired
    private BackingTrackRepository backingTrackRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private EntityManager entityManager;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private AnalysisService analysisService;
    private AnalysisStateService analysisStateService;
    private Statistics statistics;

    @BeforeEach
    void setUp() {
        ApplicationEventPublisher eventPublisher = mock(ApplicationEventPublisher.class);

        analysisService = new AnalysisService(
                analysisRepository,
                analysisReportRepository,
                playingRepository,
                new AnalysisRequestFactory(new AnalysisBarCalculator()),
                eventPublisher,
                objectMapper,
                mock(S3FileService.class));

        analysisStateService = new AnalysisStateService(
                analysisRepository,
                analysisReportRepository,
                llmCallLogRepository,
                eventPublisher,
                Clock.systemUTC());

        statistics = entityManager.getEntityManagerFactory()
                .unwrap(SessionFactory.class)
                .getStatistics();
        statistics.setStatisticsEnabled(true);
    }

    @Test
    @DisplayName("분석을 요청해도 연주 UPDATE는 발생하지 않는다")
    void createAnalysis_doesNotUpdatePlaying() {
        Playing playing = saveCompletedPlaying();
        Long userId = playing.getUser().getUserId();
        Long playingId = playing.getId();
        flushAndReset();

        analysisService.createAnalysis(userId, new AnalysisCreateRequestDTO(playingId, 1, 1));
        entityManager.flush();

        assertThat(playingUpdateCount()).isZero();
    }

    @Test
    @DisplayName("분석을 완료해도 연주 UPDATE는 발생하지 않는다")
    void completeAnalysis_doesNotUpdatePlaying() throws Exception {
        Playing playing = saveCompletedPlaying();
        Analysis analysis = analysisRepository.save(
                Analysis.createPending(playing.getUser(), playing, 1, 1, "{}"));
        Instant processingStartedAt = analysis.startProcessing(Instant.now());
        Long analysisId = analysis.getId();
        flushAndReset();

        JsonNode result = analysisResult();
        boolean completed = analysisStateService.complete(
                analysisId, processingStartedAt, result, result.toString(), report());
        entityManager.flush();

        assertThat(completed).isTrue();
        assertThat(playingUpdateCount()).isZero();
    }

    private Playing saveCompletedPlaying() {
        User user = userRepository.save(User.createFromOAuth("https://example.com/profile.png"));
        BackingTrack backingTrack = backingTrackRepository.save(BackingTrack.create(
                user, 1L, "test", "JAZZ", "C", ScaleType.MAJOR, "4/4",
                120, 300, "backing-tracks/analysis-update-test.mp3",
                null, AccessLevel.PRIVATE, Level.BASIC));

        Playing playing = Playing.createBackingTrack(user, backingTrack, 120);
        playing.start();
        playing.completeWithMidiData(
                List.of(
                        MidiEventData.of(0, MidiType.NOTE_ON, 60, 100, 0L),
                        MidiEventData.of(1, MidiType.NOTE_OFF, 60, 0, 100L)),
                "recordings/1/2026-12-17/test.webm");
        return playingRepository.save(playing);
    }

    private JsonNode analysisResult() throws Exception {
        return objectMapper.readTree("""
                {
                  "scores": {
                    "final_score": 80.0,
                    "grade": "GOOD",
                    "domains": {
                      "스케일": 80.0,
                      "텐션": 80.0,
                      "진행": 80.0,
                      "코드 연결": 80.0
                    }
                  },
                  "summary": "요약"
                }
                """);
    }

    private GeneratedAnalysisReport report() {
        return new GeneratedAnalysisReport(
                ReportGenerationType.RULE_BASED, "요약", "리포트", "test-model", "v1",
                new LlmCallMetadata(
                        LlmCallStatus.FAILED, "test-model", "v1", objectMapper.createObjectNode(),
                        null, null, null, new BigDecimal("0.30"), 100, false, "hash", "failed"));
    }

    private void flushAndReset() {
        entityManager.flush();
        entityManager.clear();
        statistics.clear();
    }

    private long playingUpdateCount() {
        return statistics.getEntityStatistics(Playing.class.getName()).getUpdateCount();
    }
}
