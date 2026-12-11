package com.momentory.letter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.momentory.common.time.DayBoundary;
import com.momentory.diary.application.DiaryEmotionService;
import com.momentory.diary.application.DiaryOriginalUpdated;
import com.momentory.diary.application.DiaryService;
import com.momentory.diary.infrastructure.DiaryRepository;
import com.momentory.letter.application.LetterService;
import com.momentory.letter.application.LetterTaskLauncher;
import com.momentory.letter.domain.Letter;
import com.momentory.letter.domain.LetterStatus;
import com.momentory.letter.infrastructure.LetterRepository;
import com.momentory.letter.infrastructure.ai.GeminiLetterWriter;
import com.momentory.letter.infrastructure.ai.GeminiLetterWriter.Body;
import com.momentory.retrospect.application.RetrospectCompleted;
import com.momentory.retrospect.domain.Emotion;
import com.momentory.retrospect.domain.RetrospectState;
import com.momentory.retrospect.domain.RetrospectStatus;
import com.momentory.retrospect.infrastructure.persistence.Retrospect;
import com.momentory.retrospect.infrastructure.persistence.RetrospectRepository;
import com.momentory.retrospect.infrastructure.persistence.RetrospectStateCodec;
import com.momentory.user.domain.User;
import com.momentory.user.infrastructure.UserRepository;

@SpringBootTest(properties = {
        "JWT_SECRET=JZP9amP0y2bXk2LG9f9piS5jH3vK9B5w7qxgEriqMA4=", "JWT_REFRESH_EXPIRATION=30d",
        "KAKAO_APP_ID=123456789", "momentory.safety.letter-gate.mode=OFF",
        "momentory.letter.actions-enabled=true", "momentory.letter.picture.enabled=false"
})
@Testcontainers(disabledWithoutDocker = true)
class LetterDeliveryIntegrationTest {
    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("pgvector/pgvector:pg17"));

    @DynamicPropertySource
    static void configureDataSource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @MockitoSpyBean LetterTaskLauncher launcher;
    @MockitoBean GeminiLetterWriter writer;
    @Autowired ApplicationEventPublisher publisher;
    @Autowired TransactionTemplate tx;
    @Autowired UserRepository users;
    @Autowired RetrospectRepository retrospects;
    @Autowired RetrospectStateCodec codec;
    @Autowired DiaryRepository diaries;
    @Autowired DiaryService diaryService;
    @Autowired DiaryEmotionService emotions;
    @Autowired LetterRepository letters;
    @Autowired LetterService service;
    @Autowired JdbcTemplate db;
    @Autowired jakarta.persistence.EntityManager entityManager;

    private final Queue<Runnable> jobs = new ConcurrentLinkedQueue<>();
    private RetrospectCompleted completion;

    @BeforeEach
    void setUp() {
        doAnswer(i -> jobs.add(i.getArgument(0, Runnable.class))).when(launcher).launch(any());
        Long userId = users.saveAndFlush(User.create()).getId();
        var state = new RetrospectState(UUID.randomUUID().toString());
        var retrospect = retrospects.saveAndFlush(Retrospect.start(userId, RetrospectStatus.COMPLETED,
                null, codec.serialize(state)));
        completion = new RetrospectCompleted(retrospect.getId(), userId,
                new RetrospectCompleted.DiaryData(Emotion.JOY, "공원에 다녀왔다.", List.of(Emotion.JOY)),
                null, List.of());
    }

    // The diary is created by the real completion listener. Backdate the synthetic diary before
    // BEFORE_COMMIT so both diary and letter belong to a day that can already be opened.
    private Letter complete() {
        tx.executeWithoutResult(status -> {
            publisher.publishEvent(completion);
            entityManager.flush();
            entityManager.clear();
            db.update("update diaries set created_at = ? where retrospect_id = ?",
                    java.sql.Timestamp.from(DayBoundary.startOfDay(DayBoundary.today().minusDays(1))),
                    completion.retrospectId());
        });
        Long diaryId = diaries.findByRetrospectId(completion.retrospectId()).orElseThrow().getId();
        return letters.findByDiaryId(diaryId).orElseThrow();
    }

    private void replay(Object event) {
        tx.executeWithoutResult(status -> publisher.publishEvent(event));
        jobs.remove().run();
    }

    private Map<String, Object> row(Long id) {
        return db.queryForMap("select * from letters where id = ?", id);
    }

    private List<Map<String, Object>> actions(Long id) {
        return db.queryForList("select * from letter_actions where letter_id = ? order by position", id);
    }

    private static Optional<Body> body(String insight) {
        return Optional.of(new Body("", insight, "질문"));
    }

    @Test
    void saturatedLauncherLeavesCommittedPendingRecoverableOnOpen() throws Exception {
        var release = new CountDownLatch(1);
        var running = new CountDownLatch(4);
        var drained = new CountDownLatch(204);
        doCallRealMethod().when(launcher).launch(any());
        Letter letter;
        try {
            // The production pool accepts four running jobs and 200 queued jobs.
            for (int i = 0; i < 204; i++) {
                launcher.launch(() -> {
                    running.countDown();
                    try {
                        release.await(20, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        drained.countDown();
                    }
                });
            }
            assertThat(running.await(10, TimeUnit.SECONDS)).isTrue();
            letter = complete();
        } finally {
            release.countDown();
            assertThat(drained.await(10, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(letter.getStatus()).isEqualTo(LetterStatus.PENDING);
        assertThat(letter.getAttemptCount()).isZero();
        verifyNoInteractions(writer);
        when(writer.writeBodyOnOpen(any())).thenReturn(body("열람으로 복구"));
        var view = service.byDate(completion.userId(), letter.getLetterDate());
        assertThat(view.insight()).isEqualTo("열람으로 복구");
        assertThat(row(letter.getId())).containsEntry("status", "READY").containsEntry("attempt_count", 1);
        assertThat(actions(letter.getId())).hasSize(3);
    }

    @Test
    void databaseFailureDuringReplacementRollsBackBodyAndActionsAndReplayRecovers() {
        when(writer.writeBody(any())).thenReturn(body("첫 편지"), body("저장 실패"), body("재시도 성공"));
        var letter = complete();
        jobs.remove().run();
        var originalActions = actions(letter.getId());
        assertThat(originalActions).hasSize(3);

        diaryService.updateOriginalByRetrospect(completion.userId(), completion.retrospectId(), "사용자가 고친 본문");
        db.execute("alter table letter_actions add constraint lab_fail_second_slot check (letter_id <> "
                + letter.getId() + " or position <> 1) not valid");
        try {
            assertThatThrownBy(jobs.remove()::run).isInstanceOf(DataIntegrityViolationException.class);
        } finally {
            db.execute("alter table letter_actions drop constraint lab_fail_second_slot");
        }
        assertThat(row(letter.getId())).containsEntry("status", "FAILED").containsEntry("insight", "첫 편지")
                .containsEntry("attempt_count", 2);
        assertThat(actions(letter.getId())).isEqualTo(originalActions);
        replay(completion);
        assertThat(row(letter.getId())).containsEntry("status", "READY").containsEntry("insight", "재시도 성공")
                .containsEntry("attempt_count", 3);
        assertThat(actions(letter.getId())).hasSize(3);
        assertThat(diaries.findById(letter.getDiaryId()).orElseThrow().getOriginal()).isEqualTo("사용자가 고친 본문");
    }

    @Test
    void lateOwnerAndReplayedCompletionPreserveOpenedLetterUserChoiceAndDiaryEdits() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(writer.writeBody(any())).thenAnswer(i -> {
            started.countDown();
            assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
            return body("늦은 결과");
        }).thenReturn(body("새 소유자"));
        var letter = complete();
        var late = CompletableFuture.runAsync(jobs.remove());
        try {
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            replay(completion); // fresh GENERATING
            assertThat(row(letter.getId())).containsEntry("attempt_count", 1);
            db.update("update letters set generation_started_at = now() - interval '61 seconds' where id = ?",
                    letter.getId());
            replay(completion); // expired claim, real retry and save
            service.chooseAction(completion.userId(), letter.getId(), 1, "점심 뒤", null, null);
            diaryService.updateOriginalByRetrospect(completion.userId(), completion.retrospectId(), "수정한 일기");
            jobs.remove().run();
            emotions.update(completion.userId(), letter.getDiaryId(), List.of(), List.of(Emotion.CALM));
            var saved = row(letter.getId());
            var choices = actions(letter.getId());
            assertThat(saved).containsEntry("status", "READY").containsEntry("insight", "새 소유자")
                    .containsEntry("attempt_count", 2);
            assertThat(saved.get("opened_at")).isNotNull();
            assertThat(choices.get(1)).containsEntry("chosen", true).containsEntry("when_label", "점심 뒤");
            release.countDown();
            late.get(10, TimeUnit.SECONDS);
            replay(completion); // completed and opened
            assertThat(row(letter.getId())).isEqualTo(saved);
            assertThat(actions(letter.getId())).isEqualTo(choices);
            assertThat(db.queryForMap("select original, primary_emotion from diaries where retrospect_id = ?",
                    completion.retrospectId())).containsEntry("original", "수정한 일기").containsEntry("primary_emotion", "CALM");
            assertThat(db.queryForObject("select count(*) from letters where user_id = ?", Long.class,
                    completion.userId())).isEqualTo(1L);
            verify(writer, times(2)).writeBody(any());
        } finally {
            release.countDown();
            late.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void rollingBackAnActualEditKeepsLetterCurrentAndDoesNotLaunchWork() {
        when(writer.writeBody(any())).thenReturn(body("첫 편지"));
        var letter = complete();
        jobs.remove().run();
        var before = row(letter.getId());
        tx.executeWithoutResult(status -> {
            diaryService.updateOriginalByRetrospect(completion.userId(), completion.retrospectId(), "취소할 수정");
            entityManager.flush();
            assertThat(row(letter.getId())).containsEntry("stale", true);
            status.setRollbackOnly();
        });
        assertThat(row(letter.getId())).isEqualTo(before);
        assertThat(diaries.findById(letter.getDiaryId()).orElseThrow().getOriginal()).isEqualTo("공원에 다녀왔다.");
        assertThat(jobs).isEmpty();
    }

    @Test
    void concurrentIdenticalRetrospectEditsScheduleOnlyOneRegeneration() throws Exception {
        when(writer.writeBody(any())).thenReturn(body("첫 편지"), body("고친 본문 편지"));
        var letter = complete();
        jobs.remove().run();
        var edited = new CompletableFuture<Void>();
        var commit = new CompletableFuture<Void>();
        var secondPid = new CompletableFuture<Integer>();
        Runnable edit = () -> diaryService.updateOriginalByRetrospect(
                completion.userId(), completion.retrospectId(), "동일한 수정");
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> tx.executeWithoutResult(status -> {
                edit.run();
                entityManager.flush();
                edited.complete(null);
                commit.orTimeout(20, TimeUnit.SECONDS).join();
            }));
            try {
                edited.get(10, TimeUnit.SECONDS);
                var second = workers.submit(() -> tx.executeWithoutResult(status -> {
                    secondPid.complete(db.queryForObject("select pg_backend_pid()", Integer.class));
                    edit.run();
                }));
                int pid = secondPid.get(10, TimeUnit.SECONDS);
                // Release the first transaction only once PostgreSQL confirms the second is waiting.
                await().atMost(10, TimeUnit.SECONDS).until(() -> Boolean.TRUE.equals(db.queryForObject(
                        "select cardinality(pg_blocking_pids(?)) > 0", Boolean.class, pid)));
                commit.complete(null);
                first.get(10, TimeUnit.SECONDS);
                second.get(10, TimeUnit.SECONDS);
            } finally {
                commit.complete(null);
            }
        }
        assertThat(jobs).hasSize(1);
        jobs.remove().run();
        assertThat(row(letter.getId())).containsEntry("insight", "고친 본문 편지").containsEntry("attempt_count", 2);
        verify(writer, times(2)).writeBody(any());
    }

    @Test
    void replayOfSameDiaryEditKeepsAlreadyRegeneratedUnopenedLetter() {
        when(writer.writeBody(any())).thenReturn(body("첫 편지"), body("고친 본문 편지"), body("중복 생성"));
        var letter = complete();
        jobs.remove().run();
        diaryService.updateOriginalByRetrospect(completion.userId(), completion.retrospectId(), "수정한 일기");
        jobs.remove().run();
        var saved = row(letter.getId());
        var slots = actions(letter.getId());
        assertThat(saved).containsEntry("insight", "고친 본문 편지").containsEntry("attempt_count", 2);
        replay(new DiaryOriginalUpdated(letter.getDiaryId()));
        assertThat(row(letter.getId())).isEqualTo(saved);
        assertThat(actions(letter.getId())).isEqualTo(slots);
        verify(writer, times(2)).writeBody(any());
    }
}
