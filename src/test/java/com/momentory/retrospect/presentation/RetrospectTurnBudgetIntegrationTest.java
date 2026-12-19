package com.momentory.retrospect.presentation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.jayway.jsonpath.JsonPath;
import com.momentory.actioncard.infrastructure.persistence.ActionCardRepository;
import com.momentory.auth.token.application.AccessTokenIssuer;
import com.momentory.diary.domain.Diary;
import com.momentory.diary.infrastructure.DiaryRepository;
import com.momentory.letter.application.LetterTaskLauncher;
import com.momentory.retrospect.domain.RetrospectStatus;
import com.momentory.retrospect.infrastructure.persistence.RetrospectRepository;
import com.momentory.user.domain.User;
import com.momentory.user.infrastructure.UserRepository;

import io.micrometer.core.instrument.MeterRegistry;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import tools.jackson.databind.json.JsonMapper;

/**
 * 마지막 턴의 시간 예산 — 실제 AI 어댑터를 모의 Gemini 서버에 붙여 HTTP 로 확인한다.
 *
 * <p>앱은 회고 요청을 45초에서 끊는다. 서버가 그보다 오래 걸리면 일기는 저장되는데 앱은 실패로 본다.
 * 이 테스트는 턴 마감을 3초로 줄여, Gemini 가 답하지 않아도 턴이 마감 안에 끝나고 대체 일기가 저장되는지 본다.
 */
@SpringBootTest(properties = {
        "JWT_SECRET=JZP9amP0y2bXk2LG9f9piS5jH3vK9B5w7qxgEriqMA4=",
        "JWT_REFRESH_EXPIRATION=30d",
        "KAKAO_APP_ID=123456789",
        "gemini.api.read-timeout=5s",
        "momentory.retrospect.turn-deadline=3s",
        "momentory.retrospect.turn-lock-wait=300ms"
})
@Testcontainers(disabledWithoutDocker = true)
class RetrospectTurnBudgetIntegrationTest {

    private static final Duration DEADLINE = Duration.ofSeconds(3);
    /** 마감 뒤 저장과 응답에 쓰는 여유. 앱 한도와 마감 사이의 여유(45초 - 38초)보다 작게 잡는다. */
    private static final Duration MARGIN = Duration.ofMillis(1500);

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("pgvector/pgvector:pg17"));

    static final MockWebServer GEMINI = new MockWebServer();
    static final FakeGemini FAKE = new FakeGemini();

    static {
        GEMINI.setDispatcher(FAKE);
        try {
            GEMINI.start();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("gemini.api.base-url", () -> GEMINI.url("/").toString());
    }

    @AfterAll
    static void stopGemini() throws IOException {
        FAKE.release();
        GEMINI.shutdown();
    }

    @Autowired WebApplicationContext webApplicationContext;
    @Autowired UserRepository userRepository;
    @Autowired RetrospectRepository retrospectRepository;
    @Autowired DiaryRepository diaryRepository;
    @Autowired ActionCardRepository actionCardRepository;
    @Autowired AccessTokenIssuer accessTokenIssuer;
    @Autowired MeterRegistry meters;

    /** 완료 뒤 편지 생성이 모의 Gemini 를 부르지 않게 막는다. */
    @MockitoBean LetterTaskLauncher launcher;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext).apply(springSecurity()).build();
        FAKE.reset();
    }

    @AfterEach
    void cleanUp() {
        FAKE.release();
        diaryRepository.deleteAllInBatch();
        actionCardRepository.deleteAllInBatch();
        retrospectRepository.deleteAllInBatch();
        userRepository.deleteAllInBatch();
    }

    @Test
    @DisplayName("Gemini 가 감정 추출과 일기 쓰기에 답하지 않아도 마지막 턴은 마감 안에 끝나고 대체 일기가 저장된다")
    void finalTurnEndsWithinTheDeadlineAndSavesAFallbackDiaryWhenGeminiHangs() throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        long id = startSession(user);
        double timeoutsBefore = calls("AI-G1", "timeout") + calls("AI-G4", "timeout");
        FAKE.hang();

        long startedAt = System.nanoTime();
        mockMvc.perform(message(user, id, "{\"content\":\"이제 그만할래\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.done").value(true))
                .andExpect(jsonPath("$.diary.diaryId").isNumber());
        Duration elapsed = Duration.ofNanos(System.nanoTime() - startedAt);

        assertThat(elapsed).isLessThan(DEADLINE.plus(MARGIN));
        // 추출과 일기 쓰기를 둘 다 시도했고(남은 시간을 나눠 썼다), 둘 다 시간 초과로 세어졌다.
        assertThat(FAKE.roles()).containsExactly("G1", "G4");
        assertThat(calls("AI-G1", "timeout") + calls("AI-G4", "timeout") - timeoutsBefore).isEqualTo(2);
        Diary saved = diaryRepository.findByRetrospectId(id).orElseThrow();
        assertThat(saved.getOriginal()).isNotBlank();
        assertThat(retrospectRepository.findById(id).orElseThrow().getStatus()).isEqualTo(RetrospectStatus.COMPLETED);
    }

    @Test
    @DisplayName("Gemini 가 제때 답하면 추출한 사건과 AI 가 쓴 일기가 그대로 저장된다")
    void finalTurnSavesTheWrittenDiaryWhenGeminiAnswersInTime() throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        long id = startSession(user);

        mockMvc.perform(message(user, id, "{\"content\":\"이제 그만할래\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.done").value(true));

        assertThat(FAKE.roles()).containsExactly("G1", "G4");
        assertThat(diaryRepository.findByRetrospectId(id).orElseThrow().getOriginal())
                .isEqualTo(String.join("\n", FakeGemini.SENTENCES));
    }

    @Test
    @DisplayName("같은 회고의 앞 요청이 끝나지 않으면 뒤 요청은 대기 상한에서 앱이 이미 아는 400 으로 끝난다")
    void aQueuedTurnGivesUpAtTheLockWaitLimitWithTheErrorTheAppAlreadyHandles() throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        long id = startSession(user);
        FAKE.hang();
        try (var worker = Executors.newSingleThreadExecutor()) {
            // 앞 요청은 마지막 턴이다. Gemini 가 답하지 않아 턴 마감(3초)까지 잠금을 쥔다.
            var first = worker.submit(() -> mockMvc.perform(message(user, id, "{\"content\":\"이제 그만할래\"}")));
            await().atMost(2, TimeUnit.SECONDS).until(() -> FAKE.roles().contains("G1"));

            long startedAt = System.nanoTime();
            mockMvc.perform(message(user, id, "{\"content\":\"뒤늦게 보낸 이야기\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                    .andExpect(jsonPath("$.message").value("잘못된 요청입니다."));
            Duration waited = Duration.ofNanos(System.nanoTime() - startedAt);

            // 앞 요청이 끝나기를 끝까지 기다리지 않았다.
            assertThat(waited).isBetween(Duration.ofMillis(300), Duration.ofMillis(1500));
            first.get(10, TimeUnit.SECONDS).andExpect(status().isOk()).andExpect(jsonPath("$.done").value(true));
        }
        // 포기한 요청은 처리되지 않았다 — 글이 저장되지 않았고 그 턴의 AI 도 부르지 않았다.
        assertThat(retrospectRepository.findById(id).orElseThrow().getStateJson()).doesNotContain("뒤늦게 보낸 이야기");
        assertThat(FAKE.roles()).doesNotContain("G2");
        assertThat(diaryRepository.findByRetrospectId(id)).isPresent();
    }

    private double calls(String role, String outcome) {
        var counter = meters.find("llm.calls").tags("role", role, "outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }

    private long startSession(User user) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/retrospect")
                        .header(HttpHeaders.AUTHORIZATION, bearer(user))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"schedules":[{"name":"면접 스터디","emotion":"anxious"}],
                                 "nickname":"정민"}"""))
                .andExpect(status().isCreated())
                .andReturn();
        Number id = JsonPath.read(result.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.sessionId");
        return id.longValue();
    }

    private MockHttpServletRequestBuilder message(User user, long sessionId, String body) {
        return post("/api/v1/retrospect/{id}/messages", sessionId)
                .header(HttpHeaders.AUTHORIZATION, bearer(user))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
    }

    private String bearer(User user) {
        return "Bearer " + accessTokenIssuer.issueAccessToken(user.getId(), user.getRole());
    }

    /**
     * 모의 Gemini — 요청의 응답 스키마로 역할을 알아보고 그 역할의 구조화 출력을 돌려준다. {@link #hang()} 뒤에는
     * {@link #release()} 까지 답하지 않는다(느린 날).
     */
    static final class FakeGemini extends Dispatcher {

        static final List<String> SENTENCES = List.of("스터디에 갔다.", "말이 막혔다.", "얼굴이 달아올랐다.",
                "집에 와서도 생각났다.", "다음에는 준비를 더 하기로 했다.");

        private final JsonMapper mapper = JsonMapper.builder().build();
        private final List<String> roles = new CopyOnWriteArrayList<>();
        private volatile CountDownLatch gate = new CountDownLatch(0);

        void reset() {
            roles.clear();
            gate = new CountDownLatch(0);
        }

        void hang() {
            gate = new CountDownLatch(1);
        }

        void release() {
            gate.countDown();
        }

        List<String> roles() {
            return List.copyOf(roles);
        }

        @Override
        public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
            String body = request.getBody().readUtf8();
            String role = body.contains("\"paragraphs\"") ? "G4" : body.contains("\"emotions\"") ? "G1" : "G2";
            roles.add(role);
            gate.await(20, TimeUnit.SECONDS);
            String inner = switch (role) {
                case "G1" -> mapper.writeValueAsString(Map.of(
                        "events", List.of(Map.of("id", 1, "label", "면접 스터디", "summary", "스터디에서 말이 막혔다",
                                "evidence", List.of(1))),
                        "emotions", List.of()));
                case "G4" -> mapper.writeValueAsString(Map.of(
                        "corrections", List.of(),
                        "paragraphs", List.of(Map.of("eventId", 1, "event", "면접 스터디", "sentences", SENTENCES))));
                default -> "{}";
            };
            return new MockResponse().addHeader("Content-Type", "application/json")
                    .setBody(mapper.writeValueAsString(Map.of("candidates",
                            List.of(Map.of("content", Map.of("parts", List.of(Map.of("text", inner))))))));
        }
    }
}
