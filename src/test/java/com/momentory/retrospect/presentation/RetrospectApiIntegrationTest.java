package com.momentory.retrospect.presentation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.jayway.jsonpath.JsonPath;
import com.momentory.auth.token.application.AccessTokenIssuer;
import com.momentory.actioncard.infrastructure.persistence.ActionCardRepository;
import com.momentory.diary.application.DiaryFromRetrospectListener;
import com.momentory.letter.application.LetterTaskLauncher;
import com.momentory.diary.domain.Diary;
import com.momentory.diary.infrastructure.DiaryRepository;
import com.momentory.retrospect.domain.Emotion;
import com.momentory.retrospect.domain.EmotionPhase;
import com.momentory.retrospect.domain.ExtractedEmotion;
import com.momentory.retrospect.domain.ExtractedEvent;
import com.momentory.retrospect.domain.RetrospectEndReason;
import com.momentory.retrospect.domain.RetrospectStatus;
import com.momentory.retrospect.domain.assistant.DiaryChatAssistant;
import com.momentory.retrospect.domain.assistant.DiaryOutput;
import com.momentory.retrospect.domain.assistant.DiaryTurn;
import com.momentory.retrospect.domain.assistant.DiaryWriter;
import com.momentory.retrospect.domain.assistant.EmotionExtraction;
import com.momentory.retrospect.domain.assistant.EmotionExtractor;
import com.momentory.retrospect.infrastructure.persistence.Retrospect;
import com.momentory.retrospect.infrastructure.persistence.RetrospectRepository;
import com.momentory.user.domain.User;
import com.momentory.user.infrastructure.UserRepository;

/**
 * 회고 REST 계약 통합 검증 (채팅흐름_v2) — 실제 HTTP + 인증 + DB 로 시작→일기작성→감정 탐색→완료까지.
 * AI 포트 4종은 모킹해 흐름을 결정적으로 만든다(실 Gemini 검증은 opt-in 통합 테스트).
 *
 * <p>v2 계약: 시작은 감정을 고르지 않고(일정 이름만), 첫 phase 는 {@code diary_chat}. 일기 작성
 * 채팅을 최대 5턴 이어가면 일기로 마무리한다({@code complete}) — 감정 · 바람을 다시 묻던 탐색 단계는 없앴다.
 * 턴 입력은 {@code content} 또는 {@code optionIds}.
 */
@SpringBootTest(properties = {
        "JWT_SECRET=JZP9amP0y2bXk2LG9f9piS5jH3vK9B5w7qxgEriqMA4=",
        "JWT_REFRESH_EXPIRATION=30d",
        "KAKAO_APP_ID=123456789"
})
@Testcontainers(disabledWithoutDocker = true)
class RetrospectApiIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("pgvector/pgvector:pg17"));

    @DynamicPropertySource
    static void configureDataSource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired WebApplicationContext webApplicationContext;
    @Autowired UserRepository userRepository;
    @Autowired RetrospectRepository retrospectRepository;
    @Autowired DiaryRepository diaryRepository;
    @Autowired ActionCardRepository actionCardRepository;
    @Autowired AccessTokenIssuer accessTokenIssuer;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired PlatformTransactionManager transactionManager;

    @MockitoBean DiaryChatAssistant diaryChatAssistant;
    @MockitoBean EmotionExtractor emotionExtractor;
    @MockitoBean DiaryWriter diaryWriter;
    @MockitoBean LetterTaskLauncher launcher;
    @MockitoSpyBean DiaryFromRetrospectListener diaryListener;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .apply(springSecurity())
                .build();

        // 일기 작성 턴 — 사건·의미·감정 표현을 채운 슬롯과 다음 질문을 돌려준다.
        when(diaryChatAssistant.turn(any(), anyString())).thenReturn(Optional.of(new DiaryTurn(
                "면접 스터디에서 말이 막혔다", List.of(), "계속 곱씹게 된다", true,
                "조금 더 들려줄래요?", null, "none", List.of(), false, false, false, false, false)));
        // 대화 끝 감정 추출 — 일기 대표 감정·태그의 근거.
        when(emotionExtractor.extract(any())).thenReturn(new EmotionExtraction(
                List.of(new ExtractedEvent(1, "면접 스터디", "면접 스터디에서 말이 막혔다", List.of(1))),
                List.of(new ExtractedEmotion(1, "우울한 느낌", Emotion.SAD, 2,
                        EmotionPhase.NOW, "우울해요", List.of(1))),
                null));
        // 짧은 기록형 일기 1종.
        when(diaryWriter.write(any())).thenReturn(Optional.of(new DiaryOutput("그냥 일기.", null)));
        // 토픽 추출은 이 테스트 범위 밖 — 빈 목록.
    }

    @AfterEach
    void cleanUp() {
        // 일기·행동 카드가 회고를 FK 로 참조하므로 그것부터 지운다.
        diaryRepository.deleteAllInBatch();
        actionCardRepository.deleteAllInBatch();
        retrospectRepository.deleteAllInBatch();
        userRepository.deleteAllInBatch();
    }

    @Test
    @DisplayName("시작 — 세션이 만들어지고 201 + 일기작성 질문 + DB에 진행중 레코드가 남는다")
    void startCreatesSessionAndPersists() throws Exception {
        User user = userRepository.saveAndFlush(User.create());

        MvcResult result = mockMvc.perform(post("/api/v1/retrospect")
                        .header(HttpHeaders.AUTHORIZATION, bearer(user))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"schedules":[{"name":"면접 스터디","emotion":"anxious"}],
                                 "nickname":"정민"}"""))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.sessionId").isNumber())
                .andExpect(jsonPath("$.reply.phase").value("diary_chat"))
                .andExpect(jsonPath("$.reply.text", Matchers.containsString("면접 스터디")))
                .andExpect(jsonPath("$.reply.options").doesNotExist())
                .andReturn();

        long sessionId = sessionId(result);
        Retrospect saved = retrospectRepository.findById(sessionId).orElseThrow();
        assertThat(saved.getUserId()).isEqualTo(user.getId());
        assertThat(saved.getStatus().name()).isEqualTo("IN_PROGRESS");
        assertThat(saved.getStateJson()).contains("면접 스터디");
    }

    @Test
    @DisplayName("시작 검증 — 잘못된 일정 감정 키는 400 {code,message}")
    void startValidationReturnsErrorContract() throws Exception {
        User user = userRepository.saveAndFlush(User.create());

        // v2 는 시작 감정을 고르지 않는다. 일정에 감정을 달 때만, 그 값이 9종 밖이면 거부한다.
        mockMvc.perform(post("/api/v1/retrospect")
                        .header(HttpHeaders.AUTHORIZATION, bearer(user))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"schedules":[{"name":"산책","emotion":"nope"}]}"""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.message", Matchers.containsString("schedules[0].emotion")));
    }

    @Test
    @DisplayName("하루 한 번 — 오늘(KST) 일기가 이미 있으면 시작은 409 {code,message}")
    void startBlockedWhenTodayDiaryAlreadyExists() throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        // 오늘 완주한 일기 한 벌 — Diary 의 @PrePersist 가 created_at 을 지금(=오늘 KST)으로 박는다.
        Retrospect done = retrospectRepository.saveAndFlush(Retrospect.start(user.getId(),
                RetrospectStatus.COMPLETED, null, "{}"));
        diaryRepository.saveAndFlush(Diary.create(user.getId(), done.getId(), "오늘 일기",
                Emotion.SAD, null));

        mockMvc.perform(post("/api/v1/retrospect")
                        .header(HttpHeaders.AUTHORIZATION, bearer(user))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"schedules":[{"name":"면접 스터디","emotion":"anxious"}],
                                 "nickname":"정민"}"""))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ALREADY_RETROSPECTED_TODAY"))
                .andExpect(jsonPath("$.message", Matchers.containsString("하루에 한 번")));

        // 가드는 시작을 막았을 뿐 — 새 회고 레코드는 남지 않는다(원래 완주 한 벌만).
        assertThat(retrospectRepository.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("하루 한 번 — 어제 일기뿐이면 오늘 시작은 막지 않는다(201)")
    void startAllowedWhenOnlyYesterdayDiaryExists() throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        Retrospect done = retrospectRepository.saveAndFlush(Retrospect.start(user.getId(),
                RetrospectStatus.COMPLETED, null, "{}"));
        Diary yesterday = diaryRepository.saveAndFlush(Diary.create(user.getId(), done.getId(),
                "어제 일기", Emotion.SAD, null));
        // created_at 을 어제로 되돌린다(@PrePersist 가 now 로 박으므로 직접 UPDATE).
        java.time.OffsetDateTime yesterdayAt = java.time.OffsetDateTime.ofInstant(
                Instant.now().minus(java.time.Duration.ofDays(1)), java.time.ZoneOffset.UTC);
        jdbcTemplate.update("UPDATE diaries SET created_at = ? WHERE id = ?",
                yesterdayAt, yesterday.getId());

        mockMvc.perform(post("/api/v1/retrospect")
                        .header(HttpHeaders.AUTHORIZATION, bearer(user))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"schedules":[{"name":"면접 스터디","emotion":"anxious"}],
                                 "nickname":"정민"}"""))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.sessionId").isNumber());
    }

    @ParameterizedTest
    @ValueSource(strings = {"없어요.", "딱히 없었어", "더는 딱히 다른 일은 없었어요.", "싫어", "안 할래요"})
    @DisplayName("다른 기억 질문에 없음으로 답하면 저장된 대화를 바탕으로 조기에 일기로 마무리한다")
    void noOtherMemoryEndsFreeChatAcrossRequests(String answer) throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        long sessionId = startSession(user);
        mockMvc.perform(message(user, sessionId, "{\"content\":\"친구를 만났어요.\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(message(user, sessionId, "{\"content\":\"반가웠어요.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.text").value(org.hamcrest.Matchers.endsWith(
                        "오늘 하루 중 다른 기억에 남는 일은 뭐였어요?")));

        mockMvc.perform(message(user, sessionId, "{\"content\":\"%s\"}".formatted(answer)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.phase").value("complete"))
                .andExpect(jsonPath("$.done").value(true))
                .andExpect(jsonPath("$.text").value(
                        "좋아요. 들려줘서 고마워요.\n오늘 이야기를 정리해뒀어요. 일기에서 천천히 확인해봐요."))
                .andExpect(jsonPath("$.wishCard").doesNotExist());
        String snapshot = retrospectRepository.findById(sessionId).orElseThrow().getStateJson();
        assertThat(((Number) JsonPath.read(snapshot, "$.diaryTurn")).intValue()).isEqualTo(3);
        assertThat((String) JsonPath.read(snapshot, "$.diaryDraft")).isEqualTo("그냥 일기.");
        // 회고가 끝났으므로 일기 테이블에 저장되고, 바람 카드는 남지 않는다.
        assertThat(diaryRepository.findByRetrospectId(sessionId)).isPresent();
        assertThat(actionCardRepository.findByRetrospectId(sessionId)).isEmpty();
    }

    @Test
    @DisplayName("다른 이야기 거절은 두 사건이어도 사건 고르기 · 감정 탐색 없이 일기로 마무리한다")
    void refusesOtherTopicCompletesWithDiary() throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        long sessionId = startSession(user);
        when(diaryChatAssistant.turn(any(), anyString())).thenReturn(Optional.of(new DiaryTurn(
                "면접", List.of("친구 만남"), null, true, "", "긴장되는 시간이었군요.",
                "none", List.of(), false, false, false, false, false)));
        when(emotionExtractor.extract(any())).thenReturn(new EmotionExtraction(
                List.of(new ExtractedEvent(1, "친구", "친구와 만난 일", List.of(1)),
                        new ExtractedEvent(2, "면접", "답변이 막혔던 면접", List.of(2, 3))), List.of(), null));
        mockMvc.perform(message(user, sessionId, "{\"content\":\"면접이 떨렸어요\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(message(user, sessionId, "{\"content\":\"준비를 많이 못 했어요\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.text").value(Matchers.endsWith("다른 기억에 남는 일은 뭐였어요?")));

        mockMvc.perform(message(user, sessionId, "{\"content\":\"싫어\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.phase").value("complete"))
                .andExpect(jsonPath("$.done").value(true))
                .andExpect(jsonPath("$.options").doesNotExist())
                .andExpect(jsonPath("$.text").value(Matchers.not(Matchers.containsString("나눠볼까요"))))
                .andExpect(jsonPath("$.wishCard").doesNotExist());
        String snapshot = retrospectRepository.findById(sessionId).orElseThrow().getStateJson();
        assertThat((Boolean) JsonPath.read(snapshot, "$.explorationEntered")).isFalse();
        assertThat((Boolean) JsonPath.read(snapshot, "$.awaitingEventSelection")).isFalse();
        assertThat((String) JsonPath.read(snapshot, "$.diaryDraft")).isEqualTo("그냥 일기.");
        assertThat(diaryRepository.findByRetrospectId(sessionId)).isPresent();
        assertThat(actionCardRepository.findByRetrospectId(sessionId)).isEmpty();
    }

    @Test
    @DisplayName("감정과 계기를 함께 말하면 공감과 감정 확인 질문을 반환하고 확인 상태를 저장한다")
    void emotionAndCauseGetEmotionConfirmAndPersistProgress() throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        long sessionId = startSession(user);
        when(diaryChatAssistant.turn(any(), anyString())).thenReturn(Optional.of(new DiaryTurn(
                "친구의 칭찬", List.of(), null, true, "칭찬받아서 기쁘셨던 거 맞아요?", "친구의 칭찬이 기쁘게 다가오셨군요.",
                "none", List.of(), false, false, false, false, true)));

        mockMvc.perform(message(user, sessionId, "{\"content\":\"친구가 칭찬해줘서 기뻤어요\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.phase").value("diary_chat"))
                .andExpect(jsonPath("$.text").value("친구의 칭찬이 기쁘게 다가오셨군요.\n칭찬받아서 기쁘셨던 거 맞아요?"));
        String snapshot = retrospectRepository.findById(sessionId).orElseThrow().getStateJson();
        assertThat((Boolean) JsonPath.read(snapshot, "$.topicCauseDiscussed")).isTrue();
        assertThat((Boolean) JsonPath.read(snapshot, "$.topicEmotionConfirmAsked")).isTrue();
        assertThat(((Number) JsonPath.read(snapshot, "$.diaryTurn")).intValue()).isEqualTo(1);
    }

    @Test
    @DisplayName("아직 전인 일정에는 이전 일을 묻고 실제 경험 답변을 첫 소재로 저장한다")
    void pendingScheduleDoesNotPersistFutureEvent() throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        long sessionId = startSession(user);
        when(diaryChatAssistant.turn(any(), anyString())).thenReturn(Optional.of(new DiaryTurn(
                "유나를 만났다", List.of(), null, false, "만나면 어떨 것 같아요?", "아직 만나기 전이시군요.",
                "none", List.of(), false, false, false, true, false)));

        mockMvc.perform(message(user, sessionId, "{\"content\":\"아직 안 만났어.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.phase").value("diary_chat"))
                .andExpect(jsonPath("$.text").value("아직 만나기 전이시군요.\n그럼 그전에는 어떤 일을 하셨어요?"));
        String pending = retrospectRepository.findById(sessionId).orElseThrow().getStateJson();
        assertThat((Object) JsonPath.read(pending, "$.event")).isNull();

        when(diaryChatAssistant.turn(any(), anyString())).thenReturn(Optional.of(new DiaryTurn(
                "오전에 산책했다", List.of(), null, false, "오전에는 산책하셨군요.", "오전에는 산책하셨군요.",
                "none", List.of(), false, false, false, false, false)));
        mockMvc.perform(message(user, sessionId, "{\"content\":\"오전에는 산책했어요.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.text").value("오전에는 산책하셨군요.\n그때 어떤 기분이 드셨나요?"));
        String past = retrospectRepository.findById(sessionId).orElseThrow().getStateJson();
        assertThat((String) JsonPath.read(past, "$.event")).isEqualTo("오전에 산책했다");
        assertThat(((Number) JsonPath.read(past, "$.topicTurn")).intValue()).isEqualTo(1);
        assertThat(((Number) JsonPath.read(past, "$.diaryTurn")).intValue()).isEqualTo(2);
    }

    @Test
    @DisplayName("감정이 있는 첫 발화는 계기를 묻고 다음 요청에서 반복 없이 소재를 전환한다")
    void emotionMovesOnAndPersistsWithoutMeaning() throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        long sessionId = startSession(user);
        when(diaryChatAssistant.turn(any(), anyString())).thenReturn(Optional.of(new DiaryTurn(
                "면접 스터디에서 말이 막혔다", List.of(), null, true,
                "그 일에 대해 어떤 생각이 들었어요?", "속상한 마음이 들었군요.",
                "none", List.of(), false, false, false, false, false)));

        mockMvc.perform(message(user, sessionId, "{\"content\":\"속상했어요.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.phase").value("diary_chat"))
                .andExpect(jsonPath("$.text").value("속상한 마음이 들었군요.\n어떤 일 때문에 그런 마음이 드셨나요?"));

        String firstSnapshot = retrospectRepository.findById(sessionId).orElseThrow().getStateJson();
        assertThat(((Number) JsonPath.read(firstSnapshot, "$.topicTurn")).intValue()).isEqualTo(1);
        assertThat((Boolean) JsonPath.read(firstSnapshot, "$.topicEmotionSeen")).isTrue();
        assertThat((Boolean) JsonPath.read(firstSnapshot, "$.topicCauseDiscussed")).isTrue();

        mockMvc.perform(message(user, sessionId, "{\"content\":\"아쉬운 마음도 들었어요.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.phase").value("diary_chat"))
                .andExpect(jsonPath("$.text").value(
                        "속상한 마음이 들었군요.\n오늘 하루 중 다른 기억에 남는 일은 뭐였어요?"));

        String snapshot = retrospectRepository.findById(sessionId).orElseThrow().getStateJson();
        assertThat((Boolean) JsonPath.read(snapshot, "$.topicEmotionSeen")).isTrue();
        assertThat((Boolean) JsonPath.read(snapshot, "$.topicMeaningSeen")).isFalse();
        assertThat(((Number) JsonPath.read(snapshot, "$.diaryTurn")).intValue()).isEqualTo(2);
        assertThat(((Number) JsonPath.read(snapshot, "$.topicTurn")).intValue()).isEqualTo(2);
    }

    @Test
    @DisplayName("일기 작성 5턴을 이어가면 감정 확인 없이 일기로 마무리한다")
    void diaryCompletesAfterFiveTurnsWithoutExploration() throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        long sessionId = startSession(user);

        for (int i = 1; i < 5; i++) {
            mockMvc.perform(message(user, sessionId,
                            "{\"content\":\"팀원이 말을 끊어서 속상했어요.\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.phase").value("diary_chat"));
        }
        mockMvc.perform(message(user, sessionId,
                        "{\"content\":\"내 의견을 존중받고 싶었어요.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.phase").value("complete"))
                .andExpect(jsonPath("$.done").value(true))
                .andExpect(jsonPath("$.wishCard").doesNotExist());

        String snapshot = retrospectRepository.findById(sessionId).orElseThrow().getStateJson();
        assertThat(((Number) JsonPath.read(snapshot, "$.diaryTurn")).intValue()).isEqualTo(5);
        assertThat(diaryRepository.findByRetrospectId(sessionId)).isPresent();
        assertThat(actionCardRepository.findByRetrospectId(sessionId)).isEmpty();
    }

    @Test
    void manualDiaryPreventsAiCompletionAndRollsBackTheSession() throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        long sessionId = startSession(user);
        var before = retrospectRepository.findById(sessionId).orElseThrow().getStateJson();
        mockMvc.perform(post("/api/v1/diaries").header(HttpHeaders.AUTHORIZATION, bearer(user))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"original\":\"직접 남긴 일기\"}"))
                .andExpect(status().isCreated());
        mockMvc.perform(message(user, sessionId, "{\"content\":\"이제 그만할래\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ALREADY_RETROSPECTED_TODAY"));
        assertThat(retrospectRepository.findById(sessionId).orElseThrow().getStateJson()).isEqualTo(before);
        assertThat(retrospectRepository.findById(sessionId).orElseThrow().getCompletedAt()).isNull();
        assertThat(diaryRepository.findByRetrospectId(sessionId)).isEmpty();
        assertThat(diaryRepository.findByUserIdOrderByCreatedAtDesc(user.getId())).singleElement()
                .extracting(Diary::getOriginal).isEqualTo("직접 남긴 일기");
    }

    @Test
    @DisplayName("완료(그만하기) — 대화 중 「그만할래」면 바람카드 없이 일기로 완료·저장된다")
    void stopRequestCompletesAndPersistsDiaryWithoutCard() throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        long sessionId = startSession(user);

        // 그만하려는 사람은 감정 탐색 없이 지금까지의 이야기로 일기를 정리해 마친다.
        MvcResult completion = mockMvc.perform(message(user, sessionId, "{\"content\":\"이제 그만할래\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.phase").value("complete"))
                .andExpect(jsonPath("$.done").value(true))
                // 방금 저장된 일기의 id 가 완료 응답에 실려 온다 — 클라이언트가 다음 조회를 기다리지
                // 않고 이 id 로 삭제할 수 있다.
                .andExpect(jsonPath("$.diary.diaryId").isNumber())
                .andExpect(jsonPath("$.diary.diary").value("그냥 일기."))
                // 감정 탐색을 거치지 않은 완료라 바람 카드는 실리지 않는다.
                .andExpect(jsonPath("$.wishCard").doesNotExist())
                .andReturn();

        Retrospect done = retrospectRepository.findById(sessionId).orElseThrow();
        assertThat(done.getStatus().name()).isEqualTo("COMPLETED");
        assertThat(done.getCompletedAt()).isNotNull();
        // 연구 지표용 — 어떻게 끝났는지와 사용자의 마지막 턴 시각이 세션 행에 남는다.
        assertThat(done.getEndReason()).isEqualTo(RetrospectEndReason.USER_REQUEST);
        assertThat(done.getLastUserTurnAt()).isNotNull().isBeforeOrEqualTo(done.getCompletedAt());
        assertThat(done.getResumeCount()).isZero();

        // 일기는 별도 테이블에 남고, 대표 감정·생성 시기도 함께 저장된다.
        Diary diary = diaryRepository.findByRetrospectId(sessionId).orElseThrow();
        int responseDiaryId = JsonPath.read(
                completion.getResponse().getContentAsString(), "$.diary.diaryId");
        assertThat((long) responseDiaryId).isEqualTo(diary.getId());
        assertThat(diary.getOriginal()).isEqualTo("그냥 일기.");
        assertThat(diary.getPrimaryEmotion()).isEqualTo(Emotion.SAD);
        assertThat(diary.getCreatedAt()).isNotNull();
    }

    @Test
    @DisplayName("소유권 — 남의 세션에는 접근할 수 없다(404)")
    void cannotAccessAnotherUsersSession() throws Exception {
        User owner = userRepository.saveAndFlush(User.create());
        User other = userRepository.saveAndFlush(User.create());
        long sessionId = startSession(owner);

        mockMvc.perform(message(other, sessionId, "{\"content\":\"안녕\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RETROSPECT_SESSION_NOT_FOUND"));
    }

    @Test
    @DisplayName("없는 세션은 404 {code,message}")
    void unknownSessionIs404() throws Exception {
        User user = userRepository.saveAndFlush(User.create());

        mockMvc.perform(message(user, 999_999L, "{\"content\":\"안녕\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RETROSPECT_SESSION_NOT_FOUND"));
    }

    @Test
    @DisplayName("인증 없으면 401")
    void requiresAuthentication() throws Exception {
        mockMvc.perform(post("/api/v1/retrospect")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"));
    }

    @Test
    @DisplayName("이어서 하기 — 오늘 진행 중인 회고의 대화와 마지막 응답을 주고, 그 세션으로 턴을 이어 간다")
    void currentReturnsInProgressSessionWithTranscriptAndLastReply() throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        long sessionId = startSession(user);
        mockMvc.perform(message(user, sessionId, "{\"content\":\"팀원이 말을 끊어서 속상했어요.\"}"))
                .andExpect(status().isOk());
        Retrospect beforeResume = retrospectRepository.findById(sessionId).orElseThrow();
        assertThat(beforeResume.getResumeCount()).isZero();
        assertThat(beforeResume.getLastResumedAt()).isNull();
        assertThat(beforeResume.getLastUserTurnAt()).isNotNull();
        assertThat(beforeResume.getEndReason()).isNull();

        mockMvc.perform(get("/api/v1/retrospect/current").header(HttpHeaders.AUTHORIZATION, bearer(user)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sessionId").value(sessionId))
                .andExpect(jsonPath("$.messages.length()").value(3))
                .andExpect(jsonPath("$.messages[0].role").value("assistant"))
                .andExpect(jsonPath("$.messages[0].text", Matchers.containsString("면접 스터디")))
                .andExpect(jsonPath("$.messages[1].role").value("user"))
                .andExpect(jsonPath("$.messages[1].text").value("팀원이 말을 끊어서 속상했어요."))
                .andExpect(jsonPath("$.reply.phase").value("diary_chat"))
                .andExpect(jsonPath("$.reply.done").value(false))
                .andExpect(jsonPath("$.reply.options").doesNotExist());

        // 조회는 대화 상태를 바꾸지 않고 다시 열렸다는 기록만 남긴다 — 같은 세션으로 다음 턴을 그대로 보낼 수 있다.
        Retrospect resumed = retrospectRepository.findById(sessionId).orElseThrow();
        assertThat(resumed.getStateJson()).isEqualTo(beforeResume.getStateJson());
        assertThat(resumed.getResumeCount()).isEqualTo(1);
        assertThat(resumed.getLastResumedAt()).isNotNull();
        mockMvc.perform(get("/api/v1/retrospect/current").header(HttpHeaders.AUTHORIZATION, bearer(user)))
                .andExpect(status().isOk());
        assertThat(retrospectRepository.findById(sessionId).orElseThrow().getResumeCount()).isEqualTo(2);

        mockMvc.perform(message(user, sessionId, "{\"content\":\"그래도 끝까지 말했어요.\"}"))
                .andExpect(status().isOk());
        assertThat(retrospectRepository.count()).isEqualTo(1);
        Retrospect continued = retrospectRepository.findById(sessionId).orElseThrow();
        assertThat(continued.getLastUserTurnAt()).isAfterOrEqualTo(continued.getLastResumedAt());
    }

    @Test
    @DisplayName("이어서 하기 기록 — 턴 처리가 먼저 읽어 둔 낡은 행을 저장해도 재개 횟수를 덮지 않고, 끝난 세션에는 남기지 않는다")
    void resumeRecordSurvivesAStaleSaveAndSkipsFinishedSessions() {
        User user = userRepository.saveAndFlush(User.create());
        Retrospect saved = retrospectRepository.saveAndFlush(
                Retrospect.start(user.getId(), RetrospectStatus.IN_PROGRESS, null, "{}"));
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        // 턴 처리가 행을 읽어 둔 사이에 「이어서 하기」 조회가 재개를 남긴다.
        Retrospect stale = retrospectRepository.findById(saved.getId()).orElseThrow();
        Integer resumed = tx.execute(status -> retrospectRepository.recordResume(saved.getId(), Instant.now()));
        assertThat(resumed).isEqualTo(1);

        // 턴 처리가 읽어 둔 값으로 행을 저장해도 재개 열은 그대로다.
        stale.sync(RetrospectStatus.COMPLETED, "{}", Instant.now(), RetrospectEndReason.WRAP_UP_ACCEPTED);
        retrospectRepository.saveAndFlush(stale);
        Retrospect reloaded = retrospectRepository.findById(saved.getId()).orElseThrow();
        assertThat(reloaded.getResumeCount()).isEqualTo(1);
        assertThat(reloaded.getLastResumedAt()).isNotNull();
        assertThat(reloaded.getEndReason()).isEqualTo(RetrospectEndReason.WRAP_UP_ACCEPTED);

        // 이미 끝난 세션은 다시 열린 것으로 세지 않는다.
        Integer afterEnd = tx.execute(status -> retrospectRepository.recordResume(saved.getId(), Instant.now()));
        assertThat(afterEnd).isZero();
        assertThat(retrospectRepository.findById(saved.getId()).orElseThrow().getResumeCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("이어서 하기 — 선택지 질문에서 멈췄으면 같은 선택지를 다시 주고 말에서는 선택지 줄을 뺀다")
    void currentRestoresPendingOptionsWithoutOptionLinesInText() throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        long sessionId = startSession(user);
        String lastBody = driveDiaryToCheckin(user, sessionId);
        List<String> labels = JsonPath.read(lastBody, "$.options[*].label");
        assertThat(labels).as(lastBody).containsExactly("이제 정리할래요", "조금 더 이야기할래요");

        MvcResult current = mockMvc.perform(get("/api/v1/retrospect/current")
                        .header(HttpHeaders.AUTHORIZATION, bearer(user)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reply.text").value(JsonPath.<String>read(lastBody, "$.text")))
                .andExpect(jsonPath("$.reply.phase").value(JsonPath.<String>read(lastBody, "$.phase")))
                .andExpect(jsonPath("$.reply.options[*].label").value(Matchers.contains(labels.toArray())))
                .andReturn();
        List<String> texts = JsonPath.read(current.getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.messages[*].text");
        assertThat(texts).noneMatch(t -> t.contains("\n  1. "));

        mockMvc.perform(message(user, sessionId, "{\"optionIds\":[\"1\"]}"))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("이어서 하기 — 진행 중인 회고가 없거나 어제 것 · 끝난 것 · 남의 것뿐이면 204")
    void currentIsNoContentWithoutTodaysInProgressSession() throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        User other = userRepository.saveAndFlush(User.create());
        mockMvc.perform(get("/api/v1/retrospect/current").header(HttpHeaders.AUTHORIZATION, bearer(user)))
                .andExpect(status().isNoContent())
                .andExpect(result -> assertThat(result.getResponse().getContentLength()).isZero());

        long yesterday = startSession(user);
        jdbcTemplate.update("UPDATE retrospects SET created_at = ? WHERE id = ?",
                java.time.OffsetDateTime.ofInstant(Instant.now().minus(java.time.Duration.ofDays(1)),
                        java.time.ZoneOffset.UTC), yesterday);
        retrospectRepository.saveAndFlush(Retrospect.start(user.getId(), RetrospectStatus.COMPLETED, null, "{}"));
        startSession(other);

        mockMvc.perform(get("/api/v1/retrospect/current").header(HttpHeaders.AUTHORIZATION, bearer(user)))
                .andExpect(status().isNoContent());
    }

    @Test
    @DisplayName("이어서 하기 — 오늘 일기를 다른 경로로 이미 저장했으면 진행 중인 회고가 있어도 204")
    void currentIsNoContentWhenTodayDiaryAlreadyExists() throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        long sessionId = startSession(user);
        diaryRepository.saveAndFlush(Diary.create(user.getId(), sessionId, "오늘 일기", Emotion.SAD, null));

        mockMvc.perform(get("/api/v1/retrospect/current").header(HttpHeaders.AUTHORIZATION, bearer(user)))
                .andExpect(status().isNoContent());
    }

    @Test
    @DisplayName("이어서 하기 — 인증 없으면 401")
    void currentRequiresAuthentication() throws Exception {
        mockMvc.perform(get("/api/v1/retrospect/current"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"));
    }


    // ── 도우미 ───────────────────────────────────────────────────────────

    @Test
    @DisplayName("안전 기록 — 위기 턴 · 같은 말 재전송(이어서 얘기하기) · 재상승을 거쳐도 회고 하나에 한 줄만 남는다")
    void crisisTurnRecordsSafetyEventOnce() throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        long sessionId = startSession(user);
        String crisis = "{\"content\":\"요즘은 그냥 죽고 싶어요\"}";

        mockMvc.perform(message(user, sessionId, crisis))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.phase").value("safety_hold"));
        assertThat(safetyEvents(sessionId)).containsExactly("IMMINENT");

        // 위기 안내 중에 같은 턴이 다시 오면 「이어서 얘기하기」로 처리되어 누적 등급이 지워진다.
        mockMvc.perform(message(user, sessionId, crisis)).andExpect(status().isOk());
        // 그 뒤 다시 위기 표현 — 같은 회고 · 같은 등급이라 줄이 늘지 않는다.
        mockMvc.perform(message(user, sessionId, crisis))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.phase").value("safety_hold"));

        assertThat(safetyEvents(sessionId)).containsExactly("IMMINENT");
        assertThat(jdbcTemplate.queryForObject("select user_id from safety_events where retrospect_id = ?",
                Long.class, sessionId)).isEqualTo(user.getId());
    }

    @Test
    @DisplayName("안전 기록 — 위기 안내가 나가지 않는 caution(욕설)은 남기지 않는다")
    void cautionDoesNotRecordSafetyEvent() throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        long sessionId = startSession(user);

        mockMvc.perform(message(user, sessionId, "{\"content\":\"아 진짜 시발 오늘 짜증났어요\"}"))
                .andExpect(status().isOk());

        assertThat(safetyEvents(sessionId)).isEmpty();
    }

    @Test
    void chatRunsOutsideTransactionAndSequentialReplayIsAnotherTurn() throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        long id = startSession(user);
        when(diaryChatAssistant.turn(any(), anyString())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return Optional.empty();
        });
        for (int i = 0; i < 2; i++) {
            mockMvc.perform(message(user, id, "{\"content\":\"오늘 산책을 다녀왔어요.\"}"))
                    .andExpect(status().isOk());
        }
        verify(diaryChatAssistant, times(2)).turn(any(), anyString());
        String json = retrospectRepository.findById(id).orElseThrow().getStateJson();
        assertThat(((Number) JsonPath.read(json, "$.diaryTurn")).intValue()).isEqualTo(2);
    }

    @Test
    void overlappingMessagesAreBothSavedWithoutRepeatingAi() throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        long id = startSession(user);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(diaryChatAssistant.turn(any(), anyString())).thenAnswer(call -> {
            if ("먼저 보낸 산책 이야기".equals(call.getArgument(1))) {
                entered.countDown();
                assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            }
            return Optional.empty();
        });
        try (var workers = Executors.newFixedThreadPool(2)) {
            var slow = workers.submit(() -> mockMvc.perform(message(user, id,
                    "{\"content\":\"먼저 보낸 산책 이야기\"}")));
            try {
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                var second = workers.submit(() -> mockMvc.perform(message(user, id,
                        "{\"content\":\"나중에 보낸 운동 이야기\"}")));
                mockMvc.perform(get("/api/v1/retrospect/current").header(HttpHeaders.AUTHORIZATION, bearer(user)))
                        .andExpect(status().isOk());
                release.countDown();
                second.get(10, TimeUnit.SECONDS).andExpect(status().isOk());
                slow.get(10, TimeUnit.SECONDS).andExpect(status().isOk());
            } finally {
                release.countDown();
            }
        }
        Retrospect saved = retrospectRepository.findById(id).orElseThrow();
        assertThat(saved.getResumeCount()).isOne();
        assertThat(saved.getStateJson()).containsSubsequence("먼저 보낸 산책 이야기", "나중에 보낸 운동 이야기");
        verify(diaryChatAssistant, times(2)).turn(any(), anyString());
    }

    @Test
    void urgentMessageDoesNotWaitForDiaryWriterOrGetLostOnCompletion() throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        long id = startSession(user);
        var writing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(diaryWriter.write(any())).thenAnswer(call -> {
            writing.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return Optional.of(new DiaryOutput("완료 일기", null));
        });
        try (var workers = Executors.newFixedThreadPool(2)) {
            var stop = workers.submit(() -> mockMvc.perform(message(user, id, "{\"content\":\"이제 그만할래\"}")));
            try {
                assertThat(writing.await(10, TimeUnit.SECONDS)).isTrue();
                var urgent = workers.submit(() -> mockMvc.perform(message(user, id,
                        "{\"content\":\"요즘은 그냥 죽고 싶어요\"}")));
                urgent.get(4, TimeUnit.SECONDS).andExpect(status().isOk())
                        .andExpect(jsonPath("$.phase").value("safety_hold"));
            } finally {
                release.countDown();
            }
            stop.get(10, TimeUnit.SECONDS).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }
        assertThat(safetyEvents(id)).containsExactly("IMMINENT");
        assertThat(diaryRepository.findByRetrospectId(id)).isEmpty();
        verify(launcher, never()).launch(any());
    }

    @Test
    void aQueuedFreeTextStillGetsItsFirstSafetyAssessmentAfterCompletion() throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        long id = startSession(user);
        var writing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(diaryWriter.write(any())).thenAnswer(call -> {
            writing.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return Optional.of(new DiaryOutput("완료 일기", null));
        });
        when(diaryChatAssistant.turn(any(), anyString())).thenReturn(Optional.of(
                new DiaryTurn(null, List.of(), null, false, null, null, "risk", List.of(),
                        false, false, false, false, false)));
        try (var workers = Executors.newFixedThreadPool(2)) {
            var stop = workers.submit(() -> mockMvc.perform(message(user, id, "{\"content\":\"이제 그만할래\"}")));
            try {
                assertThat(writing.await(10, TimeUnit.SECONDS)).isTrue();
                var queued = new AtomicReference<Thread>();
                var other = workers.submit(() -> {
                    queued.set(Thread.currentThread());
                    return mockMvc.perform(message(user, id, "{\"content\":\"늦게 도착한 이야기\"}"));
                });
                awaitLock(queued);
                release.countDown();
                stop.get(10, TimeUnit.SECONDS).andExpect(status().isOk());
                other.get(10, TimeUnit.SECONDS).andExpect(status().isOk())
                        .andExpect(jsonPath("$.phase").value("safety_hold"));
            } finally {
                release.countDown();
            }
        }
        verify(diaryChatAssistant).turn(any(), anyString());
        verify(diaryWriter).write(any());
        verify(launcher).launch(any());
        assertThat(retrospectRepository.findById(id).orElseThrow().getStatus()).isEqualTo(RetrospectStatus.COMPLETED);
        assertThat(safetyEvents(id)).containsExactly("RISK");
    }

    private static void awaitLock(AtomicReference<Thread> queued) {
        await().atMost(4, TimeUnit.SECONDS).until(() -> queued.get() != null
                && queued.get().getState() == Thread.State.WAITING
                && java.util.Arrays.stream(queued.get().getStackTrace()).anyMatch(frame ->
                        frame.getClassName().equals(java.util.concurrent.locks.ReentrantLock.class.getName())
                                && frame.getMethodName().equals("lockInterruptibly")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void queuedInputCannotResumeNewSafetyHoldOrAnswerDifferentQuestion(boolean hold) throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        long id = startSession(user);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(diaryChatAssistant.turn(any(), anyString())).thenAnswer(call -> {
            entered.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return Optional.of(new DiaryTurn(null, List.of(), null, false, null, null,
                    hold ? "risk" : "none", List.of(), false, false, false, false, false));
        });
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> mockMvc.perform(message(user, id, "{\"content\":\"먼저 보낸 이야기\"}")));
            var queued = new AtomicReference<Thread>();
            var input = hold ? "{\"content\":\"아직 안내를 보기 전입니다\"}" : "{\"optionIds\":[\"1\"]}";
            try {
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                var second = workers.submit(() -> {
                    queued.set(Thread.currentThread());
                    return mockMvc.perform(message(user, id, input));
                });
                awaitLock(queued);
                release.countDown();
                first.get(10, TimeUnit.SECONDS).andExpect(status().isOk());
                second.get(10, TimeUnit.SECONDS).andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
            } finally {
                release.countDown();
            }
        }
        verify(diaryChatAssistant).turn(any(), anyString());
        mockMvc.perform(get("/api/v1/retrospect/current").header(HttpHeaders.AUTHORIZATION, bearer(user)))
                .andExpect(jsonPath("$.reply.phase").value(hold ? "safety_hold" : "diary_chat"));
    }

    @Test
    void differentWriterCannotBeOverwrittenOrTriggerAnotherAiCall() throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        long id = startSession(user);
        when(diaryChatAssistant.turn(any(), anyString())).thenAnswer(call -> {
            if ("늦은 산책 이야기".equals(call.getArgument(1))) {
                // 별도 요청이 먼저 저장한 상태를 재현한다.
                mockMvc.perform(message(user, id, "{\"content\":\"먼저 저장된 운동 이야기\"}"))
                        .andExpect(status().isOk());
            }
            return Optional.empty();
        });
        mockMvc.perform(message(user, id, "{\"content\":\"늦은 산책 이야기\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.message").value("잘못된 요청입니다."));
        assertThat(retrospectRepository.findById(id).orElseThrow().getStateJson())
                .contains("먼저 저장된 운동 이야기").doesNotContain("늦은 산책 이야기");
        verify(diaryChatAssistant, times(2)).turn(any(), anyString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lateSafetyGuidanceSurvivesAnotherCommittedTurn(boolean completed) throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        long id = startSession(user);
        when(diaryChatAssistant.turn(any(), anyString())).thenAnswer(call -> {
            if (!"늦게 도착한 이야기".equals(call.getArgument(1))) {
                return Optional.empty();
            }
            String other = completed ? "이제 그만할래" : "먼저 저장된 운동 이야기";
            mockMvc.perform(message(user, id, "{\"content\":\"" + other + "\"}"))
                    .andExpect(status().isOk());
            return Optional.of(new DiaryTurn(null, List.of(), null, false, null, null,
                    "risk", List.of(), false, false, false, false, false));
        });
        mockMvc.perform(message(user, id, "{\"content\":\"늦게 도착한 이야기\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.phase").value("safety_hold"))
                .andExpect(jsonPath("$.safetyLevel").value("risk"))
                .andExpect(jsonPath("$.text").isNotEmpty());
        assertThat(safetyEvents(id)).containsExactly("RISK");
        Retrospect saved = retrospectRepository.findById(id).orElseThrow();
        if (completed) {
            assertThat(saved.getStatus()).isEqualTo(RetrospectStatus.COMPLETED);
            assertThat(saved.getCompletedAt()).isNotNull();
            assertThat(diaryRepository.findByRetrospectId(id)).isPresent();
            verify(launcher).launch(any());
        } else {
            assertThat(saved.getStateJson()).contains("먼저 저장된 운동 이야기", "늦게 도착한 이야기");
            mockMvc.perform(get("/api/v1/retrospect/current").header(HttpHeaders.AUTHORIZATION, bearer(user)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.reply.phase").value("safety_hold"));
        }
    }

    @Test
    void ownerIsCheckedAgainAfterAi() throws Exception {
        User owner = userRepository.saveAndFlush(User.create());
        User other = userRepository.saveAndFlush(User.create());
        long id = startSession(owner);
        String before = retrospectRepository.findById(id).orElseThrow().getStateJson();
        when(diaryChatAssistant.turn(any(), anyString())).thenAnswer(call -> {
            jdbcTemplate.update("update retrospects set user_id=? where id=?", other.getId(), id);
            return Optional.empty();
        });
        mockMvc.perform(message(owner, id, "{\"content\":\"오늘 산책을 다녀왔어요.\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RETROSPECT_SESSION_NOT_FOUND"));
        Retrospect saved = retrospectRepository.findById(id).orElseThrow();
        assertThat(saved.getUserId()).isEqualTo(other.getId());
        assertThat(saved.getStateJson()).isEqualTo(before);
    }

    @Test
    void overlappingCompletionAndReplayProduceOneDiaryAndOnePendingLetter() throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        long id = startSession(user);
        String stop = "{\"content\":\"이제 그만할래\"}";
        var both = new CyclicBarrier(2);
        when(diaryWriter.write(any())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return Optional.of(new DiaryOutput("완료 일기", null));
        });
        try (var workers = Executors.newFixedThreadPool(2)) {
            var requests = List.of(1, 2).stream().map(i -> workers.submit(() -> {
                both.await(10, TimeUnit.SECONDS);
                return mockMvc.perform(message(user, id, stop));
            })).toList();
            for (var request : requests) {
                request.get(15, TimeUnit.SECONDS).andExpect(status().isOk())
                        .andExpect(jsonPath("$.done").value(true));
            }
        }
        Retrospect done = retrospectRepository.findById(id).orElseThrow();
        assertThat(done.getStatus()).isEqualTo(RetrospectStatus.COMPLETED);
        mockMvc.perform(message(user, id, stop)).andExpect(status().isOk())
                .andExpect(jsonPath("$.done").value(true)).andExpect(jsonPath("$.diary").doesNotExist());
        assertThat(retrospectRepository.findById(id).orElseThrow().getCompletedAt()).isEqualTo(done.getCompletedAt());
        verify(emotionExtractor).extract(any());
        verify(diaryWriter).write(any());
        verify(diaryListener).on(any());
        verify(launcher).launch(any());
        assertThat(diaryRepository.count()).isOne();
        Long diaryId = diaryRepository.findByRetrospectId(id).orElseThrow().getId();
        assertThat(jdbcTemplate.queryForList("select diary_id from letters where status='PENDING' and user_id=?",
                Long.class, user.getId())).containsExactly(diaryId);
    }

    @Test
    void pendingLetterFailureRollsBackCompletionAndRetrySucceeds() throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        long id = startSession(user);
        String stop = "{\"content\":\"이제 그만할래\"}";
        String before = retrospectRepository.findById(id).orElseThrow().getStateJson();
        jdbcTemplate.execute("alter table letters add constraint test_reject_pending check (status <> 'PENDING')");
        try {
            assertThatThrownBy(() -> mockMvc.perform(message(user, id, stop)))
                    .hasStackTraceContaining("test_reject_pending");
        } finally {
            jdbcTemplate.execute("alter table letters drop constraint test_reject_pending");
        }
        Retrospect unchanged = retrospectRepository.findById(id).orElseThrow();
        assertThat(unchanged.getStateJson()).isEqualTo(before);
        assertThat(unchanged.getStatus()).isEqualTo(RetrospectStatus.IN_PROGRESS);
        assertThat(unchanged.getLastUserTurnAt()).isNull();
        assertThat(unchanged.getCompletedAt()).isNull();
        assertThat(diaryRepository.count()).isZero();
        assertThat(jdbcTemplate.queryForObject("select count(*) from letters", Long.class)).isZero();
        verify(launcher, never()).launch(any());
        mockMvc.perform(message(user, id, stop)).andExpect(status().isOk())
                .andExpect(jsonPath("$.diary.diaryId").isNumber());
        verify(launcher).launch(any());
        assertThat(diaryRepository.count()).isOne();
        assertThat(jdbcTemplate.queryForObject("select count(*) from letters", Long.class)).isOne();
    }

    @Test
    @DisplayName("시작 길이 상한 — 닉네임 30자, 관심사 100자, 일정 100개, 일정 이름 255자까지 받는다")
    void startAcceptsInputsAtLengthLimits() throws Exception {
        User user = userRepository.saveAndFlush(User.create());

        mockMvc.perform(post("/api/v1/retrospect")
                        .header(HttpHeaders.AUTHORIZATION, bearer(user))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(startBody(100, 255, 30, 100)))
                .andExpect(status().isCreated());
    }

    @ParameterizedTest(name = "[{index}] 일정 {0}개, 이름 {1}자, 닉네임 {2}자, 관심사 {3}자")
    @org.junit.jupiter.params.provider.CsvSource({ "101,1,1,1", "1,256,1,1", "1,1,31,1", "1,1,1,101" })
    @DisplayName("시작 길이 상한 — 하나라도 넘으면 400 이고 세션을 만들지 않는다")
    void startRejectsInputsOverLengthLimits(int schedules, int nameLength, int nicknameLength,
            int interestLength) throws Exception {
        User user = userRepository.saveAndFlush(User.create());

        mockMvc.perform(post("/api/v1/retrospect")
                        .header(HttpHeaders.AUTHORIZATION, bearer(user))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(startBody(schedules, nameLength, nicknameLength, interestLength)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        assertThat(retrospectRepository.count()).isZero();
    }

    @Test
    @DisplayName("턴 길이 상한 — 답변 4,000자는 받고 4,001자는 400 이며 대화에 쌓지 않는다")
    void turnContentLengthLimit() throws Exception {
        User user = userRepository.saveAndFlush(User.create());
        long sessionId = startSession(user);

        mockMvc.perform(message(user, sessionId, "{\"content\":\"" + "가".repeat(4001) + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        assertThat(retrospectRepository.findById(sessionId).orElseThrow().getStateJson())
                .doesNotContain("가".repeat(4001));

        mockMvc.perform(message(user, sessionId, "{\"content\":\"" + "가".repeat(4000) + "\"}"))
                .andExpect(status().isOk());
    }

    private static String startBody(int schedules, int nameLength, int nicknameLength, int interestLength) {
        String items = String.join(",", java.util.Collections.nCopies(schedules,
                "{\"name\":\"" + "가".repeat(nameLength) + "\"}"));
        return "{\"schedules\":[" + items + "],\"nickname\":\"" + "가".repeat(nicknameLength)
                + "\",\"interest\":\"" + "가".repeat(interestLength) + "\"}";
    }

    private List<String> safetyEvents(long retrospectId) {
        return jdbcTemplate.queryForList("select level from safety_events where retrospect_id = ? order by id",
                String.class, retrospectId);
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
        return sessionId(result);
    }

    /**
     * 일기 작성 채팅을 분기점까지 몰아준다 — phase 가 {@code diary_chat} 인 동안 자유 텍스트 턴을
     * 계속 보낸다(엔진은 최대 5턴에서 분기점을 낸다). 분기점의 phase 를 돌려준다.
     */
    /**
     * 선택지 질문에서 멈춘 상태를 만든다 — 3턴을 넘긴 뒤 단답이 이어지면 「이제 정리할래요 / 조금 더 이야기할래요」
     * 체크인이 뜬다. 그 응답 본문을 돌려준다.
     */
    private String driveDiaryToCheckin(User user, long sessionId) throws Exception {
        mockMvc.perform(message(user, sessionId, "{\"content\":\"팀원이 말을 끊어서 속상했어요.\"}"))
                .andExpect(status().isOk());
        when(diaryChatAssistant.turn(any(), anyString())).thenReturn(Optional.of(new DiaryTurn(
                "면접 스터디에서 말이 막혔다", List.of(), null, false,
                "조금 더 들려줄래요?", null, "none", List.of(), false, true, false, false, false)));
        String body = "";
        for (int i = 0; i < 5 && !body.contains("\"options\""); i++) {
            body = mockMvc.perform(message(user, sessionId, "{\"content\":\"딱히\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.phase").value("diary_chat"))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        }
        return body;
    }

    private MockHttpServletRequestBuilder message(User user, long sessionId, String body) {
        return post("/api/v1/retrospect/{id}/messages", sessionId)
                .header(HttpHeaders.AUTHORIZATION, bearer(user))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
    }

    private long sessionId(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        Number id = JsonPath.read(body, "$.sessionId");
        return id.longValue();
    }

    private String bearer(User user) {
        return "Bearer " + accessTokenIssuer.issueAccessToken(user.getId(), user.getRole());
    }
}
