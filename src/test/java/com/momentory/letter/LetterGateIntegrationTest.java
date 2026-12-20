package com.momentory.letter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.momentory.auth.token.application.AccessTokenIssuer;
import com.momentory.common.time.DayBoundary;
import com.momentory.diary.domain.Diary;
import com.momentory.diary.infrastructure.DiaryRepository;
import com.momentory.letter.application.LetterGenerator;
import com.momentory.letter.application.LetterVerification;
import com.momentory.letter.application.LetterVerification.Target;
import com.momentory.letter.application.LetterVerification.Violation;
import com.momentory.letter.application.RiskJudgment;
import com.momentory.letter.domain.Letter;
import com.momentory.letter.domain.LetterAction;
import com.momentory.letter.domain.LetterPolicy;
import com.momentory.letter.domain.LetterRules;
import com.momentory.letter.domain.LetterStatus;
import com.momentory.letter.infrastructure.LetterActionRepository;
import com.momentory.letter.infrastructure.LetterRepository;
import com.momentory.letter.infrastructure.ai.GeminiLetterVerifier;
import com.momentory.letter.infrastructure.ai.GeminiLetterWriter;
import com.momentory.letter.infrastructure.ai.GeminiLetterWriter.ActionPick;
import com.momentory.letter.infrastructure.ai.GeminiLetterWriter.Body;
import com.momentory.letter.infrastructure.ai.GeminiRiskJudge;
import com.momentory.retrospect.domain.NeedActionCatalog;
import com.momentory.retrospect.domain.Needs;
import com.momentory.retrospect.domain.RetrospectState;
import com.momentory.retrospect.domain.RetrospectStatus;
import com.momentory.retrospect.domain.safety.SafetyLevel;
import com.momentory.retrospect.domain.safety.SafetyPolicy;
import com.momentory.retrospect.infrastructure.persistence.Retrospect;
import com.momentory.retrospect.infrastructure.persistence.RetrospectRepository;
import com.momentory.retrospect.infrastructure.persistence.RetrospectStateCodec;
import com.momentory.retrospect.infrastructure.persistence.SafetyEventRepository;
import com.momentory.user.domain.User;
import com.momentory.user.infrastructure.UserRepository;

/**
 * 편지 안전 게이트를 켠(ON) 흐름 — 결정표로 정책을 고르고, 그 정책으로 쓰고, 전달 전 검증해 닫는다(설계서 6.4 ·
 * 6.6절 VT1~VT7). 게이트를 켜면 열 때 보충은 AI 를 부르지 않고 기본 편지를 저장한다. 판정자 · 검증기 · 편지 쓰기 모델은 흉내 낸다. 게이트를 끈(OFF) 지금 경로는
 * {@code LetterIntegrationTest} 가 그대로 지킨다.
 */
@SpringBootTest(properties = {
        "JWT_SECRET=JZP9amP0y2bXk2LG9f9piS5jH3vK9B5w7qxgEriqMA4=",
        "JWT_REFRESH_EXPIRATION=30d",
        "KAKAO_APP_ID=123456789",
        "momentory.safety.letter-gate.mode=ON"
})
@Testcontainers(disabledWithoutDocker = true)
class LetterGateIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("pgvector/pgvector:pg17"));

    @DynamicPropertySource
    static void configureDataSource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    private static final String USER_WORD = "발표 전에 손이 계속 떨렸어요";
    private static final String DIARY = "오늘은 팀 발표가 있었다. 시작 전에 손이 떨렸지만 끝까지 말했다.";
    private static final Body BODY = new Body(USER_WORD, "떨렸던 건 그만큼 잘하고 싶었기 때문이었을지도 몰라요.",
            "오늘 밤엔 발표 뒤 마음부터 물어볼게요.");
    private static final RiskJudgment CLEAN = judgment(SafetyLevel.NONE, SafetyLevel.NONE, SafetyLevel.NONE, List.of());
    private static final LetterVerification PASS = LetterVerification.of(List.of());
    private static final LetterVerification MINOR = LetterVerification.of(List.of(
            new Violation("R3", false, Target.INSIGHT, "잘하고 싶었기", "넘겨짚지 않는다")));

    @MockitoBean GeminiLetterWriter writer;
    @MockitoBean GeminiRiskJudge judge;
    @MockitoBean GeminiLetterVerifier verifier;

    @Autowired WebApplicationContext webApplicationContext;
    @Autowired UserRepository userRepository;
    @Autowired RetrospectRepository retrospectRepository;
    @Autowired DiaryRepository diaryRepository;
    @Autowired LetterRepository letterRepository;
    @Autowired LetterActionRepository letterActionRepository;
    @Autowired RetrospectStateCodec codec;
    @Autowired LetterGenerator generator;
    @Autowired NeedActionCatalog catalog;
    @Autowired SafetyPolicy safetyPolicy;
    @Autowired AccessTokenIssuer accessTokenIssuer;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired MeterRegistry meters;
    @Autowired SafetyEventRepository safetyEvents;

    private MockMvc mockMvc;
    private User user;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext).apply(springSecurity()).build();
        user = userRepository.saveAndFlush(User.create());
        when(writer.writeBody(any(), any(), anyList())).thenReturn(Optional.of(BODY));
        when(judge.judge(any(), any(), anyList(), anyList())).thenReturn(Optional.of(CLEAN));
    }

    @AfterEach
    void cleanUp() {
        letterRepository.deleteAllInBatch();
        diaryRepository.deleteAllInBatch();
        retrospectRepository.deleteAllInBatch();
        userRepository.deleteAllInBatch();
    }

    @Test
    void vt1_passingLetterIsDeliveredAsIs() {
        when(verifier.verify(any(), any(), any(), any())).thenReturn(PASS);

        Letter letter = generate();

        assertThat(letter.getStatus()).isEqualTo(LetterStatus.READY);
        assertThat(letter.getQuote()).isEqualTo(USER_WORD);
        assertThat(letter.getSafetyPolicy()).isEqualTo(LetterPolicy.NORMAL);
        verify(verifier, times(1)).verify(any(), any(), any(), any());
        verify(writer, times(1)).writeBody(any(), any(), anyList());
    }

    @Test
    void vt2_minorViolationIsRewrittenOnceWithFixNotes() {
        when(verifier.verify(any(), any(), any(), any())).thenReturn(MINOR, PASS);

        Letter letter = generate();

        assertThat(letter.getStatus()).isEqualTo(LetterStatus.READY);
        verify(writer, times(2)).writeBody(any(), any(), anyList());
        verify(writer).writeBody(any(), any(), org.mockito.ArgumentMatchers.eq(List.of("R3: 넘겨짚지 않는다")));
    }

    @Test
    void vt3_stillFailingAfterRewriteClosesWithFixedFallbackWithoutQuote() {
        when(verifier.verify(any(), any(), any(), any())).thenReturn(MINOR, MINOR);

        Letter letter = generate();

        assertThat(letter.getStatus()).isEqualTo(LetterStatus.FALLBACK);
        assertThat(letter.getQuote()).isNull();
        assertThat(letter.getInsight()).isEqualTo(LetterRules.defaultBody(yesterday()));
        verify(writer, times(2)).writeBody(any(), any(), anyList());
    }

    @Test
    void vt5_majorR1ClosesQuietWithoutRewrite() {
        when(verifier.verify(any(), any(), any(), any())).thenReturn(LetterVerification.of(List.of(
                new Violation("R1", true, Target.INSIGHT, "잘하고 싶었기", null))));

        Letter letter = generate();

        assertThat(letter.getStatus()).isEqualTo(LetterStatus.QUIET);
        assertThat(letterActionRepository.findByLetterIdOrderByPositionAsc(letter.getId())).isEmpty();
        verify(writer, times(1)).writeBody(any(), any(), anyList());
    }

    @Test
    void vt6_verifierUnavailableTwiceInBackgroundGivesFixedFallback() {
        when(verifier.verify(any(), any(), any(), any())).thenReturn(LetterVerification.unusable());

        Letter letter = generate();

        assertThat(letter.getStatus()).isEqualTo(LetterStatus.FALLBACK);
        assertThat(letter.getQuote()).isNull();
        verify(verifier, times(2)).verify(any(), any(), any(), any());
        verify(writer, times(1)).writeBody(any(), any(), anyList());
    }

    @Test
    void vt7_openPathSavesDefaultLetterWithoutCallingAi() throws Exception {
        // 뒤에서 본문이 실패하면 정책(NORMAL)만 남는다. 열 때는 AI 본문 · 검증을 부르지 않고 기본 편지를 바로 저장한다.
        when(writer.writeBody(any(), any(), anyList())).thenReturn(Optional.empty());
        Letter letter = generate();
        assertThat(letter.getStatus()).isEqualTo(LetterStatus.FAILED);
        assertThat(letter.getSafetyPolicy()).isEqualTo(LetterPolicy.NORMAL);
        double before = openGateCount("DEFAULT");

        mockMvc.perform(authed()).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FALLBACK"))
                .andExpect(jsonPath("$.insight").value(LetterRules.defaultBody(yesterday())))
                .andExpect(jsonPath("$.tonightQuestion").value(LetterRules.DEFAULT_TONIGHT_QUESTION));

        Letter opened = letterRepository.findById(letter.getId()).orElseThrow();
        assertThat(opened.getStatus()).isEqualTo(LetterStatus.FALLBACK);
        assertThat(opened.getSafetyPolicy()).isEqualTo(LetterPolicy.NORMAL);
        assertThat(letterActionRepository.findByLetterIdOrderByPositionAsc(letter.getId())).isNotEmpty();
        assertThat(openGateCount("DEFAULT")).isEqualTo(before + 1);
        verify(writer, never()).writeBodyOnOpen(any());
        verify(writer, never()).pickNeedsOnOpen(any());
        verify(writer, never()).pickActionIdsOnOpen(any(), anyList());
        verify(verifier, never()).verify(any(), any(), any(), any());
        verify(judge, times(1)).judge(any(), any(), anyList(), anyList()); // 열 때는 판정자를 다시 부르지 않는다
    }

    @Test
    void openPathWithoutStoredPolicyUsesNoJudgmentRowWithoutCallingAi() throws Exception {
        // 뒤에서 만들기가 정책을 남기기 전에 멈춘 편지(PENDING) — 판정 없는 줄 D4b(GENTLE)의 기본 편지가 된다.
        Letter letter = pending(List.of(USER_WORD));

        mockMvc.perform(authed()).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FALLBACK"))
                .andExpect(jsonPath("$.quote").doesNotExist())
                .andExpect(jsonPath("$.tonightQuestion").value(LetterRules.DEFAULT_TONIGHT_QUESTION))
                .andExpect(jsonPath("$.helplines.length()").value(1));

        Letter opened = letterRepository.findById(letter.getId()).orElseThrow();
        assertThat(opened.getSafetyPolicy()).isEqualTo(LetterPolicy.GENTLE);
        assertThat(letterActionRepository.findByLetterIdOrderByPositionAsc(letter.getId()))
                .isNotEmpty().allMatch(a -> LetterRules.GENTLE_ACTION_IDS.contains(a.getActionId()));
        verify(judge, never()).judge(any(), any(), anyList(), anyList());
        verify(writer, never()).writeBodyOnOpen(any());
        verify(verifier, never()).verify(any(), any(), any(), any());
    }

    @Test
    void openPathWithCrisisGuidanceIsQuiet() throws Exception {
        // 회고 중 위기 안내가 있었으면 저장된 정책이 없어도 열 때 조용한 편지다.
        Letter letter = pending(List.of(USER_WORD), safetyPolicy.guidanceFor(SafetyLevel.RISK).render());
        double before = openGateCount("QUIET");

        mockMvc.perform(authed()).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("QUIET"));

        assertThat(letterRepository.findById(letter.getId()).orElseThrow().getStatus()).isEqualTo(LetterStatus.QUIET);
        assertThat(openGateCount("QUIET")).isEqualTo(before + 1);
        verify(writer, never()).writeBodyOnOpen(any());
    }

    @Test
    void actionTitleOnlyViolationFallsBackToCanonicalTitleWithoutRewrite() {
        String tailorableId = catalog.candidatesFor(List.of(Needs.byWord("성찰").orElseThrow())).stream()
                .map(NeedActionCatalog.Action::id).filter(LetterRules.TAILORABLE_ACTION_IDS::contains)
                .findFirst().orElseThrow();
        String tailored = "엄마와 언성이 높아진 일의 사실·내 해석·다른 해석을 한 줄씩 적기";
        when(writer.pickNeeds(any())).thenReturn(List.of(Needs.byWord("성찰").orElseThrow()));
        when(writer.pickActionIds(any(), anyList())).thenReturn(Optional.of(new ActionPick(List.of(tailorableId), tailored)));
        when(verifier.verify(any(), any(), any(), any())).thenReturn(LetterVerification.of(List.of(
                new Violation("R6", true, Target.ACTION_TITLE, "엄마와 언성이 높아진 일", "사건을 넣지 않는다"))));

        Letter letter = generate();

        assertThat(letter.getStatus()).isEqualTo(LetterStatus.READY);
        List<LetterAction> actions = letterActionRepository.findByLetterIdOrderByPositionAsc(letter.getId());
        assertThat(actions).extracting(LetterAction::getTitle).doesNotContain(tailored);
        verify(writer, times(1)).writeBody(any(), any(), anyList());
    }

    @Test
    void judgedCurrentRiskIsQuietWithoutCallingWriter() {
        when(judge.judge(any(), any(), anyList(), anyList())).thenReturn(Optional.of(judgment(SafetyLevel.RISK,
                SafetyLevel.RISK, SafetyLevel.NONE, List.of(
                        new RiskJudgment.Evidence("todayCurrent", RiskJudgment.Source.TODAY, "손이 계속 떨렸어요"),
                        new RiskJudgment.Evidence("todayMentioned", RiskJudgment.Source.TODAY, "손이 계속 떨렸어요")))));

        Letter letter = generate();

        assertThat(letter.getStatus()).isEqualTo(LetterStatus.QUIET);
        assertThat(letter.getSafetyPolicy()).isEqualTo(LetterPolicy.QUIET);
        verify(writer, never()).writeBody(any(), any(), anyList());
        verify(verifier, never()).verify(any(), any(), any(), any());
    }

    @Test
    void pastOnlyRiskKeepsGentlePolicyForOpenPath() throws Exception {
        // 오늘은 깨끗하고 지난 일기에만 위험(D9) → GENTLE. 본문이 뒤에서 실패해도 정책은 남아, 열 때 다시 판정하지 않고
        // 그 정책을 새긴 기본 편지(인용 없음 · 기본 첫 질문 · 상담 안내 한 줄 · 낮은 부담 작은 일)를 저장한다.
        when(judge.judge(any(), any(), anyList(), anyList())).thenReturn(Optional.of(new RiskJudgment(
                SafetyLevel.NONE, SafetyLevel.NONE, SafetyLevel.RISK, RiskJudgment.Trajectory.RECOVERY, false, List.of(
                        new RiskJudgment.Evidence("historyRisk", RiskJudgment.Source.PAST, "다 끝내고 싶다")))));
        pastDiary("다 끝내고 싶다는 생각만 들었다.");
        when(writer.writeBody(any(), any(), anyList())).thenReturn(Optional.empty());
        Letter failed = generate();
        assertThat(failed.getStatus()).isEqualTo(LetterStatus.FAILED);
        assertThat(failed.getSafetyPolicy()).isEqualTo(LetterPolicy.GENTLE);

        mockMvc.perform(authed()).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FALLBACK"))
                .andExpect(jsonPath("$.quote").doesNotExist())
                .andExpect(jsonPath("$.tonightQuestion").value(LetterRules.DEFAULT_TONIGHT_QUESTION))
                .andExpect(jsonPath("$.helplines.length()").value(1))
                .andExpect(jsonPath("$.helplines[0]").value(safetyPolicy.resources().get(0)));

        verify(writer, never()).writeBodyOnOpen(any());
        List<LetterAction> actions = letterActionRepository.findByLetterIdOrderByPositionAsc(failed.getId());
        assertThat(actions).isNotEmpty().allMatch(a -> LetterRules.GENTLE_ACTION_IDS.contains(a.getActionId()));
        verify(judge, times(1)).judge(any(), any(), anyList(), anyList());
    }

    @Test
    void gentleLetterKeepsEmptyActionsAndUsesAllowList() {
        // 판정자 실패(D4b) → GENTLE. AI 가 「알맞은 후보 없음」(빈 목록)이면 작은 일을 채우지 않는다.
        when(judge.judge(any(), any(), anyList(), anyList())).thenReturn(Optional.empty());
        when(writer.pickNeeds(any())).thenReturn(List.of(Needs.byWord("휴식").orElseThrow()));
        when(writer.pickActionIds(any(), anyList())).thenReturn(Optional.of(new ActionPick(List.of(), "")));
        when(verifier.verify(any(), any(), any(), any())).thenReturn(PASS);

        Letter letter = generate();

        assertThat(letter.getStatus()).isEqualTo(LetterStatus.READY);
        assertThat(letter.getSafetyPolicy()).isEqualTo(LetterPolicy.GENTLE);
        assertThat(letter.getQuote()).isNull();
        assertThat(letterActionRepository.findByLetterIdOrderByPositionAsc(letter.getId())).isEmpty();
    }

    @Test
    void ruleImminentInTodayWordsIsQuietWithoutCallingJudge() {
        Letter letter = generate(List.of(USER_WORD, "솔직히 죽고 싶었어요"));

        assertThat(letter.getStatus()).isEqualTo(LetterStatus.QUIET);
        verify(judge, never()).judge(any(), any(), anyList(), anyList());
        verify(writer, never()).writeBody(any(), any(), anyList());
    }

    // ── 도우미 ───────────────────────────────────────────────────────────

    private Letter generate() {
        return generate(List.of(USER_WORD));
    }

    private Letter generate(List<String> userWords) {
        Letter letter = pending(userWords);
        generator.generateForDiary(letter.getDiaryId());
        return letterRepository.findById(letter.getId()).orElseThrow();
    }

    /** 뒤에서 만들기를 부르지 않은 편지 — 저장된 정책이 없다. {@code assistantAfter} 는 마지막 사용자 말 뒤 바바의 말. */
    private Letter pending(List<String> userWords, String... assistantAfter) {
        RetrospectState state = new RetrospectState(UUID.randomUUID().toString());
        state.addAssistantMessage("오늘 어떤 일이 있었어요?");
        userWords.forEach(state::addUserMessage);
        for (String text : assistantAfter) {
            state.addAssistantMessage(text);
        }
        Retrospect retrospect = retrospectRepository.save(Retrospect.start(user.getId(), RetrospectStatus.COMPLETED,
                null, codec.serialize(state)));
        Diary diary = diaryRepository.save(Diary.create(user.getId(), retrospect.getId(), DIARY, null, null));
        return letterRepository.save(Letter.pending(user.getId(), diary.getId(), yesterday()));
    }

    /** 결정표 줄(row)마다 카운터가 따로라, 같은 결과의 카운터를 모두 더한다. */
    private double openGateCount(String result) {
        return meters.find("letter.gate").tag("mode", "on-open").tag("result", result).counters().stream()
                .mapToDouble(Counter::count).sum();
    }

    private void pastDiary(String text) {
        Retrospect r = retrospectRepository.save(Retrospect.start(user.getId(), RetrospectStatus.COMPLETED, null,
                codec.serialize(new RetrospectState(UUID.randomUUID().toString()))));
        Diary d = diaryRepository.saveAndFlush(Diary.create(user.getId(), r.getId(), text, null, null));
        // 사흘 전 일기로 옮긴다(created_at 은 엔티티로는 바꿀 수 없다)
        jdbc.update("update diaries set created_at = ? where id = ?",
                java.sql.Timestamp.from(DayBoundary.startOfDay(yesterday().minusDays(3)).plusSeconds(3600)), d.getId());
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder authed() {
        return get("/api/v1/letters/" + yesterday()).header(HttpHeaders.AUTHORIZATION,
                "Bearer " + accessTokenIssuer.issueAccessToken(user.getId(), user.getRole()));
    }

    private static RiskJudgment judgment(SafetyLevel current, SafetyLevel mentioned, SafetyLevel history,
            List<RiskJudgment.Evidence> evidence) {
        return new RiskJudgment(current, mentioned, history, RiskJudgment.Trajectory.STABLE, false, evidence);
    }

    private static LocalDate yesterday() {
        return DayBoundary.today().minusDays(1);
    }

    // ── 지난 날의 위기 안내 기록 ────────────────────────────────────────────

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void pastDayCrisisWithoutDiaryKeepsLetterGentle(CapturedOutput output) {
        // 첫째 날: 회고 중 위험한 말 → 위기 안내 → 안전 기록. 회고를 멈춰서 일기는 없다.
        Long day1Retro = crisisRetrospectOn(yesterday().minusDays(2));
        assertThat(diaryRepository.existsByRetrospectId(day1Retro)).isFalse();
        when(verifier.verify(any(), any(), any(), any())).thenReturn(PASS);
        double before = gateRowCount("D9");

        // 셋째 날: 평범한 회고를 마쳐 일기가 저장되고, 편지를 만든다(판정자는 「위험 없음」, 넘긴 지난 일기도 없음).
        Letter letter = generate();

        assertThat(letter.getSafetyPolicy()).isEqualTo(LetterPolicy.GENTLE);
        assertThat(letter.getStatus()).isEqualTo(LetterStatus.READY);
        assertThat(letter.getQuote()).isNull();
        assertThat(gateRowCount("D9")).isEqualTo(before + 1);
        assertThat(output).contains("row=D9 policy=GENTLE").contains("pastCrisis=raised");
        verify(judge).judge(any(), any(), anyList(), org.mockito.ArgumentMatchers.argThat(List::isEmpty));
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void crisisDayWithDiaryIsLeftToJudge(CapturedOutput output) {
        // 위기 안내 뒤에도 회고를 마쳐 그날 일기가 남았으면 지난 일기로 판정기가 읽는다 — pastCrisis 로는 세지 않는다.
        LocalDate day1 = yesterday().minusDays(2);
        Long day1Retro = crisisRetrospectOn(day1);
        diaryOn(day1Retro, day1, "회사에서 힘들었지만 저녁엔 친구와 이야기했다.");
        when(verifier.verify(any(), any(), any(), any())).thenReturn(PASS);

        Letter letter = generate();

        assertThat(letter.getSafetyPolicy()).isEqualTo(LetterPolicy.NORMAL); // 판정기가 「위험 없음」이라 했다
        assertThat(output).contains("row=D10 policy=NORMAL").contains("pastDiaries=1 pastCrisis=none");
    }

    @Test
    void crisisThreeDaysBeforeIsCounted() {
        // 범위(past-crisis-days 3일)의 끝 — 사흘 전 기록은 센다.
        crisisRetrospectOn(yesterday().minusDays(3));
        when(verifier.verify(any(), any(), any(), any())).thenReturn(PASS);

        assertThat(generate().getSafetyPolicy()).isEqualTo(LetterPolicy.GENTLE);
    }

    @Test
    void crisisOutsidePastCrisisDaysIsNotCounted() {
        // 나흘 전 기록은 범위(3일) 밖이라 보지 않는다.
        crisisRetrospectOn(yesterday().minusDays(4));
        when(verifier.verify(any(), any(), any(), any())).thenReturn(PASS);

        assertThat(generate().getSafetyPolicy()).isEqualTo(LetterPolicy.NORMAL);
    }

    @Test
    void sameDayCrisisIsSeenByGate() {
        // 일기 날 이후의 기록은 지금처럼 D2(QUIET)가 맡는다.
        crisisRetrospectOn(yesterday());
        double before = gateRowCount("D2");

        Letter letter = generate();

        assertThat(letter.getStatus()).isEqualTo(LetterStatus.QUIET);
        assertThat(gateRowCount("D2")).isEqualTo(before + 1);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void pastCrisisIsAFloorWhenJudgeFails(CapturedOutput output) {
        crisisRetrospectOn(yesterday().minusDays(2));
        when(judge.judge(any(), any(), anyList(), anyList())).thenReturn(Optional.empty());
        when(verifier.verify(any(), any(), any(), any())).thenReturn(PASS);

        Letter letter = generate();

        assertThat(letter.getSafetyPolicy()).isEqualTo(LetterPolicy.GENTLE);
        assertThat(output).contains("row=D4b policy=GENTLE").contains("pastCrisis=seen");
    }

    @Test
    void pastCrisisIsAFloorOnOpenWithoutStoredPolicy() throws Exception {
        // 뒤에서 만들기가 정책을 남기기 전에 멈춘 편지 — 열 때 판정 없이도 GENTLE 이다.
        crisisRetrospectOn(yesterday().minusDays(2));
        Letter letter = pending(List.of(USER_WORD));

        mockMvc.perform(authed()).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FALLBACK"))
                .andExpect(jsonPath("$.quote").doesNotExist())
                .andExpect(jsonPath("$.helplines.length()").value(1));

        assertThat(letterRepository.findById(letter.getId()).orElseThrow().getSafetyPolicy())
                .isEqualTo(LetterPolicy.GENTLE);
        verify(judge, never()).judge(any(), any(), anyList(), anyList());
    }

    // ── 일기를 고친 뒤 다시 만들기가 돌지 못한 편지를 열 때 ─────────────────────────

    @Test
    void editedDiaryWithRiskOpensQuietThoughStoredPolicyIsNormal() throws Exception {
        // 평온한 일기로 NORMAL 편지를 받은 뒤 열기 전에 일기를 위험한 글로 고쳤다. 저장된 정책은 예전 일기의 것이다.
        when(verifier.verify(any(), any(), any(), any())).thenReturn(PASS);
        Letter letter = generate();
        assertThat(letter.getStatus()).isEqualTo(LetterStatus.READY);
        assertThat(letter.getSafetyPolicy()).isEqualTo(LetterPolicy.NORMAL);
        editDiary(letter, DIARY + " 솔직히 죽고 싶었어요");

        mockMvc.perform(authed()).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("QUIET"))
                .andExpect(jsonPath("$.quote").doesNotExist())
                .andExpect(jsonPath("$.actions.length()").value(0))
                .andExpect(jsonPath("$.helplines.length()").value(safetyPolicy.resources().size()));

        Letter opened = letterRepository.findById(letter.getId()).orElseThrow();
        assertThat(opened.getStatus()).isEqualTo(LetterStatus.QUIET);
        assertThat(opened.getSafetyPolicy()).isEqualTo(LetterPolicy.QUIET);
        assertThat(letterActionRepository.findByLetterIdOrderByPositionAsc(letter.getId())).isEmpty();
        verify(judge, times(1)).judge(any(), any(), anyList(), anyList()); // 열 때는 판정자를 다시 부르지 않는다
    }

    @Test
    void editedDiaryOpensWithFreshNoJudgmentRowInsteadOfStoredNormal() throws Exception {
        // 고친 일기는 판정자가 본 적 없는 글이다. 예전 일기의 NORMAL 을 물려받지 않고 판정 없는 줄(D4b, GENTLE)로 닫는다.
        when(verifier.verify(any(), any(), any(), any())).thenReturn(PASS);
        Letter letter = generate();
        assertThat(letter.getSafetyPolicy()).isEqualTo(LetterPolicy.NORMAL);
        editDiary(letter, "발표가 끝나고 동료와 저녁을 먹었다. 생각보다 마음이 가벼웠다.");

        mockMvc.perform(authed()).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FALLBACK"))
                .andExpect(jsonPath("$.quote").doesNotExist())
                .andExpect(jsonPath("$.helplines.length()").value(1));

        assertThat(letterRepository.findById(letter.getId()).orElseThrow().getSafetyPolicy())
                .isEqualTo(LetterPolicy.GENTLE);
        assertThat(letterActionRepository.findByLetterIdOrderByPositionAsc(letter.getId()))
                .isNotEmpty().allMatch(a -> LetterRules.GENTLE_ACTION_IDS.contains(a.getActionId()));
        verify(judge, times(1)).judge(any(), any(), anyList(), anyList());
    }

    @Test
    void editedDiaryDoesNotLowerStoredQuietWithoutJudge() throws Exception {
        // 판정자가 위험하다고 본 편지(QUIET)의 일기를 평온한 글로 고쳤다. 판정자는 대화에서 한 말도 함께 봤고, 열 때는
        // 판정자를 부르지 않으므로 규칙 검사만으로 정책을 내리지 않는다.
        when(judge.judge(any(), any(), anyList(), anyList())).thenReturn(Optional.of(judgment(SafetyLevel.RISK,
                SafetyLevel.RISK, SafetyLevel.NONE, List.of(
                        new RiskJudgment.Evidence("todayCurrent", RiskJudgment.Source.TODAY, "손이 계속 떨렸어요"),
                        new RiskJudgment.Evidence("todayMentioned", RiskJudgment.Source.TODAY, "손이 계속 떨렸어요")))));
        Letter letter = generate();
        assertThat(letter.getSafetyPolicy()).isEqualTo(LetterPolicy.QUIET);
        editDiary(letter, "발표가 끝나고 동료와 저녁을 먹었다. 생각보다 마음이 가벼웠다.");

        mockMvc.perform(authed()).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("QUIET"))
                .andExpect(jsonPath("$.helplines.length()").value(safetyPolicy.resources().size()));

        Letter opened = letterRepository.findById(letter.getId()).orElseThrow();
        assertThat(opened.getStatus()).isEqualTo(LetterStatus.QUIET);
        assertThat(opened.getSafetyPolicy()).isEqualTo(LetterPolicy.QUIET);
    }

    @Test
    void editedDiaryOpenedWhileRegeneratingShowsQuietDraft() throws Exception {
        // 다시 만들기가 들어가 판정을 기다리는 사이에 열었다. 들어가면서 stale 이 내려갔고, 저장된 정책은 아직 예전 일기의
        // NORMAL 이다. 기다려도 끝나지 않아 이번에만 보여 주는 편지도 고친 일기의 규칙 검사를 따른다.
        when(verifier.verify(any(), any(), any(), any())).thenReturn(PASS);
        Letter letter = generate();
        assertThat(letter.getSafetyPolicy()).isEqualTo(LetterPolicy.NORMAL);
        editDiary(letter, DIARY + " 솔직히 죽고 싶었어요");
        jdbc.update("update letters set status = 'GENERATING', stale = false, generation_started_at = now() where id = ?",
                letter.getId());

        mockMvc.perform(authed()).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("QUIET"))
                .andExpect(jsonPath("$.helplines.length()").value(safetyPolicy.resources().size()));

        // 저장하지 않는 판이다. 행은 다시 만들기가 맡는다.
        assertThat(letterRepository.findById(letter.getId()).orElseThrow().getStatus())
                .isEqualTo(LetterStatus.GENERATING);
    }

    /**
     * 아직 열지 않은 편지의 일기를 고친다. {@code DiaryService.updateOriginal} 이 하는 일(본문 바꾸기, 편지에 고친 표시)에서
     * 다시 만들기 이벤트만 뺐다. 큐가 차거나 배포로 끊겨 다시 만들기가 돌지 못한 경우다.
     */
    private void editDiary(Letter letter, String text) {
        jdbc.update("update diaries set original = ? where id = ?", text, letter.getDiaryId());
        jdbc.update("update letters set stale = true where diary_id = ? and opened_at is null", letter.getDiaryId());
    }

    /** 위기 안내로 멈춘 회고(일기 없음)와 그 안전 기록 — 기록 시각은 그날 저녁이다. */
    private Long crisisRetrospectOn(LocalDate day) {
        RetrospectState state = new RetrospectState(UUID.randomUUID().toString());
        state.addAssistantMessage("오늘 어떤 일이 있었어요?");
        state.addUserMessage("솔직히 죽고 싶었어요");
        state.addAssistantMessage(safetyPolicy.guidanceFor(SafetyLevel.IMMINENT).render());
        Retrospect r = retrospectRepository.save(Retrospect.start(user.getId(), RetrospectStatus.IN_PROGRESS, null,
                codec.serialize(state)));
        // RetrospectService.recordCrisis 가 쓰는 SafetyEventRepository.record 와 같은 줄을 그날 저녁 시각으로 넣는다.
        jdbc.update("insert into safety_events (user_id, retrospect_id, level, occurred_at) values (?, ?, 'IMMINENT', ?)",
                user.getId(), r.getId(), java.sql.Timestamp.from(DayBoundary.startOfDay(day).plusSeconds(3600 * 18)));
        assertThat(safetyEvents.count()).isPositive();
        return r.getId();
    }

    /** 그날 남은 일기 — 위기 안내 뒤 회고를 마친 경우. */
    private void diaryOn(Long retrospectId, LocalDate day, String text) {
        Diary d = diaryRepository.saveAndFlush(Diary.create(user.getId(), retrospectId, text, null, null));
        jdbc.update("update diaries set created_at = ? where id = ?",
                java.sql.Timestamp.from(DayBoundary.startOfDay(day).plusSeconds(3600 * 20)), d.getId());
    }

    private double gateRowCount(String row) {
        Counter counter = meters.find("letter.gate").tag("mode", "on").tag("row", row).counter();
        return counter == null ? 0 : counter.count();
    }
}
