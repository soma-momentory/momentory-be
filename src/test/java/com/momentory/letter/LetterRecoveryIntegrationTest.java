package com.momentory.letter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.momentory.common.time.DayBoundary;
import com.momentory.diary.domain.Diary;
import com.momentory.diary.infrastructure.DiaryRepository;
import com.momentory.letter.application.LetterPictureGenerator;
import com.momentory.letter.application.LetterRecovery;
import com.momentory.letter.application.LetterVerification;
import com.momentory.letter.application.RiskJudgment;
import com.momentory.letter.domain.Letter;
import com.momentory.letter.domain.LetterPictureStatus;
import com.momentory.letter.domain.LetterStatus;
import com.momentory.letter.infrastructure.LetterPictureRepository;
import com.momentory.letter.infrastructure.LetterRepository;
import com.momentory.letter.infrastructure.ai.GeminiLetterVerifier;
import com.momentory.letter.infrastructure.ai.GeminiLetterWriter;
import com.momentory.letter.infrastructure.ai.GeminiLetterWriter.Body;
import com.momentory.letter.infrastructure.ai.GeminiPictureDrawer;
import com.momentory.letter.infrastructure.ai.GeminiPictureDrawer.Drawn;
import com.momentory.letter.infrastructure.ai.GeminiRiskJudge;
import com.momentory.letter.infrastructure.ai.GeminiScenePlanner;
import com.momentory.letter.infrastructure.ai.GeminiScenePlanner.Panel;
import com.momentory.letter.infrastructure.ai.GeminiScenePlanner.Plan;
import com.momentory.retrospect.domain.RetrospectState;
import com.momentory.retrospect.domain.RetrospectStatus;
import com.momentory.retrospect.domain.safety.SafetyLevel;
import com.momentory.retrospect.infrastructure.persistence.Retrospect;
import com.momentory.retrospect.infrastructure.persistence.RetrospectRepository;
import com.momentory.retrospect.infrastructure.persistence.RetrospectStateCodec;
import com.momentory.user.domain.User;
import com.momentory.user.infrastructure.UserRepository;

/**
 * 배포로 끊긴 편지와 그림을 다시 만드는 시작 복구(R2b-02). 배포 때 큐는 버려지고, 진행 중이던 작업은 끊겨 행이
 * PENDING, GENERATING, FAILED 로 남는다. 게이트 ON 과 그림 켜짐에서 본다(게이트 OFF 는 {@code LetterIntegrationTest}).
 */
@SpringBootTest(properties = {
        "JWT_SECRET=JZP9amP0y2bXk2LG9f9piS5jH3vK9B5w7qxgEriqMA4=",
        "JWT_REFRESH_EXPIRATION=30d",
        "KAKAO_APP_ID=123456789",
        "momentory.letter.picture.enabled=true",
        "momentory.safety.letter-gate.mode=ON"
})
@Testcontainers(disabledWithoutDocker = true)
class LetterRecoveryIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("pgvector/pgvector:pg17"));

    @DynamicPropertySource
    static void configureDataSource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    private static final String DIARY = "친구들이랑 학교에서 떠들면서 놀았다. 같이 있어서 행복했다.";
    private static final Plan PLAN = new Plan(List.of(), List.of(
            new Panel("a classroom", "Baba chats", "big grin", "none"),
            new Panel("a hallway", "Baba walks", "beaming", "none"),
            new Panel("a bench", "Baba sits", "tender smile", "none"),
            new Panel("a path home", "Baba walks home", "peaceful", "none")));

    @MockitoBean GeminiLetterWriter writer;
    @MockitoBean GeminiRiskJudge judge;
    @MockitoBean GeminiLetterVerifier verifier;
    @MockitoBean GeminiScenePlanner planner;
    @MockitoBean GeminiPictureDrawer drawer;

    @Autowired UserRepository userRepository;
    @Autowired RetrospectRepository retrospectRepository;
    @Autowired DiaryRepository diaryRepository;
    @Autowired LetterRepository letterRepository;
    @Autowired LetterPictureRepository pictureRepository;
    @Autowired LetterPictureGenerator pictureGenerator;
    @Autowired LetterRecovery recovery;
    @Autowired RetrospectStateCodec codec;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        when(judge.judge(any(), any(), anyList(), anyList())).thenReturn(Optional.of(new RiskJudgment(SafetyLevel.NONE,
                SafetyLevel.NONE, SafetyLevel.NONE, RiskJudgment.Trajectory.STABLE, false, List.of())));
        when(verifier.verify(any(), any(), any(), any())).thenReturn(LetterVerification.of(List.of()));
        when(writer.writeBody(any(), any(), anyList())).thenReturn(Optional.of(
                new Body(null, "친구가 곁에 있어 하루가 따뜻했네요.", "오늘 밤엔 친구 이야기부터 물어볼게요.")));
        when(planner.plan(anyLong(), anyString())).thenReturn(Optional.of(PLAN));
        when(planner.model()).thenReturn("plan-model");
        when(drawer.draw(anyLong(), any())).thenReturn(Optional.of(new Drawn(png(), "image/png")));
        when(drawer.model()).thenReturn("image-model");
    }

    @AfterEach
    void cleanUp() {
        await().atMost(Duration.ofSeconds(15)).until(() -> letterRepository.findAll().stream()
                .noneMatch(l -> l.getStatus() == LetterStatus.GENERATING
                        && l.getGenerationStartedAt().isAfter(java.time.Instant.now().minusSeconds(60))));
        letterRepository.deleteAllInBatch();
        diaryRepository.deleteAllInBatch();
        retrospectRepository.deleteAllInBatch();
        userRepository.deleteAllInBatch();
    }

    // ── 그림: 끊긴 그리기에 다시 들어가기 ──────────────────────────────────

    @Test
    void pictureLeftGeneratingByRestartIsDrawnAgain() {
        User user = userRepository.saveAndFlush(User.create());
        Letter letter = readyLetter(user, yesterday());
        stuckPicture(letter.getId(), "20 minutes");

        pictureGenerator.generateForDiary(letter.getDiaryId());

        assertThat(pictureRepository.findById(letter.getId()).orElseThrow().getStatus())
                .isEqualTo(LetterPictureStatus.READY);
        verify(drawer, times(1)).draw(anyLong(), any());
    }

    @Test
    void pictureInterruptedByShutdownStaysGeneratingForRecovery() throws Exception {
        // 배포 때 실행기의 shutdownNow 가 그리는 스레드를 끊는다. HTTP 클라이언트는 끊김 표시를 되살린 채
        // 예외를 내고, 그리기는 빈 결과를 돌려준다. 이때 FAILED 로 닫으면 다시 그릴 길이 없다.
        when(drawer.draw(anyLong(), any())).thenAnswer(inv -> {
            Thread.currentThread().interrupt();
            return Optional.empty();
        });
        User user = userRepository.saveAndFlush(User.create());
        Letter letter = readyLetter(user, yesterday());

        Thread worker = new Thread(() -> pictureGenerator.generateForDiary(letter.getDiaryId()));
        worker.start();
        worker.join();

        assertThat(pictureRepository.findById(letter.getId()).orElseThrow().getStatus())
                .isEqualTo(LetterPictureStatus.GENERATING);
    }

    @Test
    void pictureSaveIsSkippedWhenItsClaimWasTakenOver() {
        User user = userRepository.saveAndFlush(User.create());
        Letter letter = readyLetter(user, yesterday());
        when(drawer.draw(anyLong(), any())).thenAnswer(inv -> {
            // 끊긴 줄 알고 다른 쪽이 다시 들어간 것과 같다 — 들어간 시각이 바뀌었다.
            jdbc.update("update letter_pictures set started_at = now() + interval '1 second' where letter_id = ?",
                    letter.getId());
            return Optional.of(new Drawn(png(), "image/png"));
        });

        pictureGenerator.generateForDiary(letter.getDiaryId());

        var picture = pictureRepository.findById(letter.getId()).orElseThrow();
        assertThat(picture.getStatus()).isEqualTo(LetterPictureStatus.GENERATING);
        assertThat(picture.getImage()).isNull();
    }

    // ── 시작 복구 ────────────────────────────────────────────────────────

    @Test
    void recoveryRelaunchesOnlyOldUnfinishedRowsUnderAttemptLimit() {
        // 다시 넣을 것: 큐에서 버려진 편지, 만들다 끊긴 편지, 끊겨 실패로 닫힌 편지, 그리다 끊긴 그림.
        Letter queued = letter(newUser(), yesterday(), "PENDING", 0, "20 minutes");
        Letter cut = letter(newUser(), yesterday(), "GENERATING", 1, "20 minutes");
        Letter failed = letter(newUser(), DayBoundary.today(), "FAILED", 1, "20 minutes");
        Letter drawing = readyLetter(newUser(), yesterday());
        stuckPicture(drawing.getId(), "20 minutes");
        // 건드리지 않을 것: 기준 시간 안의 행, 시도 상한에 닿은 행, 다시 들어갔다 또 멈춘 그림, 오래된 날의 편지.
        Letter young = letter(newUser(), yesterday(), "PENDING", 0, "1 minute");
        Letter youngDrawing = readyLetter(newUser(), yesterday());
        stuckPicture(youngDrawing.getId(), "1 minute");
        Letter exhausted = letter(newUser(), yesterday(), "FAILED", 3, "20 minutes");
        Letter retried = readyLetter(newUser(), yesterday());
        stuckPicture(retried.getId(), "20 minutes");
        jdbc.update("update letter_pictures set created_at = now() - interval '40 minutes' where letter_id = ?",
                retried.getId());
        Letter old = letter(newUser(), DayBoundary.today().minusDays(3), "PENDING", 0, "3 days");

        assertThat(recovery.recover()).isEqualTo(4);

        await().atMost(Duration.ofSeconds(10)).until(() -> List.of(queued, cut, failed, drawing).stream()
                .allMatch(l -> pictureRepository.findById(l.getId()).map(p -> p.isReady()).orElse(false)));
        for (Letter l : List.of(queued, cut, failed)) {
            Letter saved = letterRepository.findById(l.getId()).orElseThrow();
            assertThat(saved.getStatus()).isEqualTo(LetterStatus.READY);
            assertThat(saved.getAttemptCount()).isEqualTo(l.getAttemptCount() + 1);
        }
        verify(writer, times(3)).writeBody(any(), any(), anyList());

        assertThat(statusOf(young)).isEqualTo("PENDING");
        assertThat(pictureRepository.findById(youngDrawing.getId()).orElseThrow().getStatus())
                .isEqualTo(LetterPictureStatus.GENERATING);
        assertThat(statusOf(exhausted)).isEqualTo("FAILED");
        assertThat(letterRepository.findById(exhausted.getId()).orElseThrow().getAttemptCount()).isEqualTo(3);
        assertThat(pictureRepository.findById(retried.getId()).orElseThrow().getStatus())
                .isEqualTo(LetterPictureStatus.GENERATING);
        assertThat(statusOf(old)).isEqualTo("PENDING");
        verify(planner, never()).plan(org.mockito.ArgumentMatchers.eq(youngDrawing.getId()), anyString());
        verify(planner, never()).plan(org.mockito.ArgumentMatchers.eq(retried.getId()), anyString());
    }

    @Test
    void recoveringTheSameRowsTwiceWritesAndDrawsOnce() {
        Letter queued = letter(newUser(), yesterday(), "PENDING", 0, "20 minutes");
        Letter drawing = readyLetter(newUser(), yesterday());
        stuckPicture(drawing.getId(), "20 minutes");

        recovery.recover();
        recovery.recover();

        await().atMost(Duration.ofSeconds(10)).until(() -> List.of(queued, drawing).stream()
                .allMatch(l -> pictureRepository.findById(l.getId()).map(p -> p.isReady()).orElse(false)));
        verify(writer, times(1)).writeBody(any(), any(), anyList());
        verify(planner, times(1)).plan(org.mockito.ArgumentMatchers.eq(queued.getId()), anyString());
        verify(planner, times(1)).plan(org.mockito.ArgumentMatchers.eq(drawing.getId()), anyString());
        assertThat(letterRepository.findById(queued.getId()).orElseThrow().getAttemptCount()).isEqualTo(1);
    }

    @Test
    void recoverySkipsRowsTouchedAfterThisProcessStarted() {
        // 새 프로세스가 뜬 지 한 시간 — 20분 전 행은 이 프로세스가 넣은 것이라 큐에 아직 있다.
        Object startedAt = ReflectionTestUtils.getField(recovery, "startedAt");
        ReflectionTestUtils.setField(recovery, "startedAt", java.time.Instant.now().minus(Duration.ofHours(1)));
        try {
            Letter queued = letter(newUser(), yesterday(), "PENDING", 0, "20 minutes");
            Letter drawing = readyLetter(newUser(), yesterday());
            stuckPicture(drawing.getId(), "20 minutes");

            assertThat(recovery.recover()).isZero();

            assertThat(statusOf(queued)).isEqualTo("PENDING");
            assertThat(pictureRepository.findById(drawing.getId()).orElseThrow().getStatus())
                    .isEqualTo(LetterPictureStatus.GENERATING);
        } finally {
            ReflectionTestUtils.setField(recovery, "startedAt", startedAt);
        }
    }

    @Test
    void recoveredRegenerationAfterDiaryEditDoesNotDrawPicture() {
        // 한 번 다 만든 편지(generated_at 있음)의 일기를 고쳐 다시 만들던 중 배포로 끊겼다.
        // 수정으로 다시 만든 편지에는 그림을 새로 그리지 않는다(2026-11-18 결정).
        Letter regenerating = letter(newUser(), yesterday(), "GENERATING", 1, "20 minutes");
        jdbc.update("update letters set generated_at = now() - interval '1 day' where id = ?", regenerating.getId());

        assertThat(recovery.recover()).isEqualTo(1);

        await().atMost(Duration.ofSeconds(10)).until(() -> "READY".equals(statusOf(regenerating)));
        verify(writer, times(1)).writeBody(any(), any(), anyList());
        assertThat(pictureRepository.existsById(regenerating.getId())).isFalse();
        verify(planner, never()).plan(anyLong(), anyString());
    }

    // ── 도우미 ───────────────────────────────────────────────────────────

    /** 편지는 사용자마다 하루 한 통이라 행마다 사용자를 따로 만든다. */
    private User newUser() {
        return userRepository.saveAndFlush(User.create());
    }

    private Diary diaryOf(User user) {
        RetrospectState state = new RetrospectState(UUID.randomUUID().toString());
        state.addAssistantMessage("오늘 어떤 일이 있었어요?");
        state.addUserMessage("친구들이랑 놀아서 좋았어요");
        Retrospect retrospect = retrospectRepository.save(Retrospect.start(user.getId(),
                RetrospectStatus.COMPLETED, null, codec.serialize(state)));
        return diaryRepository.save(Diary.create(user.getId(), retrospect.getId(), DIARY, null, null));
    }

    private Letter readyLetter(User user, LocalDate date) {
        Diary diary = diaryOf(user);
        Letter letter = letterRepository.save(Letter.pending(user.getId(), diary.getId(), date));
        jdbc.update("update letters set status = 'READY', insight = '편지 본문', safety_policy = 'NORMAL' where id = ?",
                letter.getId());
        return letterRepository.findById(letter.getId()).orElseThrow();
    }

    /** 상태, 시도 횟수, 마지막으로 손댄 시각을 정해 둔 편지 행. */
    private Letter letter(User user, LocalDate date, String status, int attempts, String age) {
        Diary diary = diaryOf(user);
        Letter letter = letterRepository.save(Letter.pending(user.getId(), diary.getId(), date));
        jdbc.update("update letters set status = ?, attempt_count = ?, updated_at = now() - cast(? as interval), "
                + "generation_started_at = case when ? = 'PENDING' then null else now() - cast(? as interval) end "
                + "where id = ?", status, attempts, age, status, age, letter.getId());
        return letterRepository.findById(letter.getId()).orElseThrow();
    }

    private String statusOf(Letter letter) {
        return jdbc.queryForObject("select status from letters where id = ?", String.class, letter.getId());
    }

    /** 그리던 중 끊긴 그림 행 — 처음 들어간 그대로라 started_at 과 created_at 이 같다. */
    private void stuckPicture(Long letterId, String age) {
        jdbc.update("insert into letter_pictures (letter_id, status, prompt_version, started_at, created_at, updated_at) "
                + "values (?, 'GENERATING', 'picture-v1', now() - cast(? as interval), now() - cast(? as interval), "
                + "now() - cast(? as interval))", letterId, age, age, age);
    }

    private static LocalDate yesterday() {
        return DayBoundary.today().minusDays(1);
    }

    private static byte[] png() {
        BufferedImage img = new BufferedImage(60, 80, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            ImageIO.write(img, "png", out);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return out.toByteArray();
    }
}
