package com.mr.domain.playing.repository;

import com.mr.domain.backingtrack.entity.BackingTrack;
import com.mr.domain.backingtrack.entity.enums.AccessLevel;
import com.mr.domain.backingtrack.entity.enums.Level;
import com.mr.domain.backingtrack.entity.enums.ScaleType;
import com.mr.domain.backingtrack.repository.BackingTrackRepository;
import com.mr.domain.playing.entity.MidiEventData;
import com.mr.domain.playing.entity.Playing;
import com.mr.domain.playing.entity.enums.MidiType;
import com.mr.domain.user.entity.User;
import com.mr.domain.user.repository.UserRepository;
import jakarta.persistence.EntityManager;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest(properties = "spring.flyway.enabled=false")
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class PlayingMidiUpdateTest {

    private static final String RECORDING_KEY = "recordings/1/2026-12-17/test.webm";

    @Autowired
    private PlayingRepository playingRepository;

    @Autowired
    private BackingTrackRepository backingTrackRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private EntityManager entityManager;

    private Statistics statistics;

    @BeforeEach
    void setUp() {
        statistics = entityManager.getEntityManagerFactory()
                .unwrap(SessionFactory.class)
                .getStatistics();
        statistics.setStatisticsEnabled(true);
    }

    @Test
    @DisplayName("완료된 연주를 조회만 하면 UPDATE가 발생하지 않는다")
    void readOnly_doesNotUpdatePlaying() {
        // given
        Playing playing = startedPlaying();
        playing.completeWithMidiData(midiEvents(), RECORDING_KEY);
        Long playingId = playingRepository.save(playing).getId();
        flushAndReset();

        // when: 조회만 하고 아무 값도 바꾸지 않는다
        playingRepository.findById(playingId).orElseThrow();
        entityManager.flush();

        // then
        assertThat(playingUpdateCount()).isZero();
    }

    @Test
    @DisplayName("연주를 완료하면 UPDATE는 한 번만 발생한다")
    void complete_updatesPlayingOnce() {
        // given
        Playing started = playingRepository.save(startedPlaying());
        Long playingId = started.getId();
        Long userId = started.getUser().getUserId();
        flushAndReset();

        // when: saveMidiEvents와 같은 순서 (완료 처리 -> 주간 합계 조회 -> 커밋 시점 flush)
        Playing playing = playingRepository.findByIdAndDeletedAtIsNull(playingId).orElseThrow();
        playing.completeWithMidiData(midiEvents(), RECORDING_KEY);
        playingRepository.sumDurationSecExcludeCurrent(
                userId, playing.getStatus(), Instant.now().minus(7, ChronoUnit.DAYS), playingId);
        entityManager.flush();

        // then
        assertThat(playingUpdateCount()).isEqualTo(1);

        entityManager.clear();
        Playing saved = playingRepository.findById(playingId).orElseThrow();
        assertThat(saved.getMidiData()).containsExactlyElementsOf(midiEvents());
    }

    private Playing startedPlaying() {
        User user = userRepository.save(User.createFromOAuth("https://example.com/profile.png"));
        BackingTrack backingTrack = backingTrackRepository.save(BackingTrack.create(
                user, 1L, "test", "JAZZ", "C", ScaleType.MAJOR, "4/4",
                120, 300, "backing-tracks/midi-update-test.mp3",
                null, AccessLevel.PRIVATE, Level.BASIC));

        Playing playing = Playing.createBackingTrack(user, backingTrack, 120);
        playing.start();
        return playing;
    }

    private List<MidiEventData> midiEvents() {
        return List.of(
                MidiEventData.of(0, MidiType.NOTE_ON, 60, 100, 0L),
                MidiEventData.of(1, MidiType.NOTE_OFF, 60, 0, 100L)
        );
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