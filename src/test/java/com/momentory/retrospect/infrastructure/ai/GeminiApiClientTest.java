package com.momentory.retrospect.infrastructure.ai;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import com.momentory.retrospect.application.metering.CallLog;
import com.momentory.retrospect.application.metering.LlmCallRecorded;
import com.momentory.retrospect.domain.RetrospectState;
import com.momentory.retrospect.domain.TurnBudget;
import com.momentory.retrospect.domain.assistant.DiaryOutput;
import com.momentory.retrospect.infrastructure.ai.GeminiStructuredOutputs.GeminiNeeds;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Gemini REST 직접 호출 클라이언트 단위 검증 — 요청 형태·구조화 출력 파싱·usage 집계·예외 무전파.
 * 실제 Gemini 없이 MockWebServer 로 응답을 흉내 낸다.
 */
class GeminiApiClientTest {

    private final ObjectMapper mapper = JsonMapper.builder().build();
    private MockWebServer server;
    private List<Object> events;
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    @BeforeEach
    void startServer() throws IOException {
        server = new MockWebServer();
        server.start();
        events = new ArrayList<>();
    }

    @AfterEach
    void stopServer() throws IOException {
        server.shutdown();
    }

    @Test
    void parsesStructuredOutputAndRecordsUsage() throws Exception {
        String inner = mapper.writeValueAsString(
                new DiaryOutput("답변이 막혀 불안했던 것 같네요.", null));
        server.enqueue(jsonResponse(mapper.writeValueAsString(Map.of(
                "candidates", List.of(Map.of("content", Map.of("parts", List.of(Map.of("text", inner))))),
                "usageMetadata", Map.of("promptTokenCount", 100, "candidatesTokenCount", 20,
                        "cachedContentTokenCount", 5),
                "modelVersion", "gemini-flash-lite-latest"))));

        Optional<DiaryOutput> result = client().generate(request("이해 확인 부탁"),
                DiaryOutput.class);

        assertThat(result).isPresent();
        assertThat(result.get().diary()).isEqualTo("답변이 막혀 불안했던 것 같네요.");

        RecordedRequest recorded = server.takeRequest();
        assertThat(recorded.getPath())
                .isEqualTo("/v1beta/models/gemini-flash-lite-latest:generateContent");
        assertThat(recorded.getHeader("x-goog-api-key")).isEqualTo("test-key");
        String body = recorded.getBody().readUtf8();
        assertThat(body).contains("systemInstruction");
        assertThat(body).contains("responseSchema");
        assertThat(body).contains("application/json");
        assertThat(body).contains("이해 확인 부탁");

        assertThat(events).hasSize(1);
        CallLog log = ((LlmCallRecorded) events.get(0)).log();
        assertThat(log.inTokens()).isEqualTo(100);
        assertThat(log.outTokens()).isEqualTo(20);
        assertThat(log.cachedTokens()).isEqualTo(5);
    }

    @Test
    void returnsEmptyOnServerErrorWithoutThrowing() {
        server.enqueue(new MockResponse().setResponseCode(500));

        Optional<DiaryOutput> result = client().generate(request("q"), DiaryOutput.class);

        assertThat(result).isEmpty();
    }

    @Test
    void needSelectionUsesWordArraySchemaAndParsesWords() throws Exception {
        String inner = mapper.writeValueAsString(new GeminiNeeds(List.of("휴식", "인정")));
        server.enqueue(jsonResponse(mapper.writeValueAsString(Map.of(
                "candidates", List.of(Map.of("content", Map.of("parts", List.of(Map.of("text", inner)))))))));

        Optional<GeminiNeeds> result = client().generate(request("고정 목록에서 바람 고르기"), GeminiNeeds.class);

        assertThat(result).isPresent();
        assertThat(result.orElseThrow().words()).containsExactly("휴식", "인정");
        var body = mapper.readTree(server.takeRequest().getBody().readUtf8());
        var schema = body.path("generationConfig").path("responseSchema");
        assertThat(schema.path("properties").has("words")).isTrue();
    }

    @Test
    void returnsEmptyWhenNoCandidateText() throws Exception {
        server.enqueue(jsonResponse(mapper.writeValueAsString(Map.of(
                "candidates", List.of(),
                "usageMetadata", Map.of("promptTokenCount", 1, "candidatesTokenCount", 0)))));

        Optional<DiaryOutput> result = client().generate(request("q"), DiaryOutput.class);

        assertThat(result).isEmpty();
    }

    @Test
    void returnsEmptyWhenSafetyBlocked() throws Exception {
        // 하드 차단(finishReason=SAFETY + blocked) — 텍스트 없이 폴백으로 떨어진다. 추가 호출 0회.
        server.enqueue(jsonResponse(mapper.writeValueAsString(Map.of(
                "candidates", List.of(Map.of(
                        "finishReason", "SAFETY",
                        "safetyRatings", List.of(Map.of(
                                "category", "HARM_CATEGORY_DANGEROUS_CONTENT",
                                "probability", "HIGH",
                                "blocked", true)))),
                "usageMetadata", Map.of("promptTokenCount", 50, "candidatesTokenCount", 0)))));

        Optional<DiaryOutput> result = client().generate(request("q"), DiaryOutput.class);

        assertThat(result).isEmpty();
        assertThat(events).isEmpty(); // 안전 차단은 성공 계측을 남기지 않는다
    }

    @Test
    void passesThroughWhenSafetyRatingHighButNotBlocked() throws Exception {
        // 위기·슬픔을 다루는 정상 응답 — 등급은 HIGH 지만 blocked=false 다. 막지 않고 통과시킨다.
        String inner = mapper.writeValueAsString(new DiaryOutput("많이 힘드셨겠어요.", null));
        server.enqueue(jsonResponse(mapper.writeValueAsString(Map.of(
                "candidates", List.of(Map.of(
                        "content", Map.of("parts", List.of(Map.of("text", inner))),
                        "finishReason", "STOP",
                        "safetyRatings", List.of(Map.of(
                                "category", "HARM_CATEGORY_DANGEROUS_CONTENT",
                                "probability", "HIGH",
                                "blocked", false)))),
                "usageMetadata", Map.of("promptTokenCount", 10, "candidatesTokenCount", 5)))));

        Optional<DiaryOutput> result = client().generate(request("q"), DiaryOutput.class);

        assertThat(result).isPresent();
        assertThat(result.get().diary()).isEqualTo("많이 힘드셨겠어요.");
    }

    @Test
    void returnsEmptyWhenOutputLeaksSystemPrompt() throws Exception {
        // 인젝션이 하드닝을 뚫어 모델이 지시문을 뱉은 경우 — 유저에게 안 보이고 폴백으로.
        String leaked = mapper.writeValueAsString(new DiaryOutput(
                "네, 저는 momentory 의 감정 회고 상담사입니다. CBT(인지행동치료) 원리로 돕습니다.", null));
        server.enqueue(jsonResponse(mapper.writeValueAsString(Map.of(
                "candidates", List.of(Map.of("content", Map.of("parts", List.of(Map.of("text", leaked))))),
                "usageMetadata", Map.of("promptTokenCount", 10, "candidatesTokenCount", 30)))));

        Optional<DiaryOutput> result = client().generate(request("q"), DiaryOutput.class);

        assertThat(result).isEmpty();
        assertThat(events).isEmpty(); // 유출 응답은 성공 계측을 남기지 않는다
    }

    @Test
    void everyCallIsCountedByRoleAndOutcomeSoThatSilentFailuresShowUp() throws Exception {
        // HTTP 200 으로 대체 답이 나가는 실패들이다. 카운터가 없으면 어떤 지표에도 잡히지 않는다.
        server.enqueue(new MockResponse().setResponseCode(429));
        server.enqueue(new MockResponse().setResponseCode(429));
        server.enqueue(new MockResponse().setResponseCode(402));
        server.enqueue(new MockResponse().setResponseCode(400));
        server.enqueue(new MockResponse().setResponseCode(503));
        server.enqueue(structured("{\"diary\": 틀린 JSON"));
        server.enqueue(jsonResponse(mapper.writeValueAsString(Map.of("candidates", List.of()))));
        server.enqueue(jsonResponse(mapper.writeValueAsString(Map.of(
                "candidates", List.of(Map.of("finishReason", "SAFETY"))))));
        server.enqueue(structured(mapper.writeValueAsString(new DiaryOutput("잘 받은 일기.", null))));
        for (int i = 0; i < 9; i++) {
            client().generate(request("q"), DiaryOutput.class);
        }
        // 읽기 한도를 넘긴 호출.
        server.enqueue(jsonResponse("{}").setHeadersDelay(1, java.util.concurrent.TimeUnit.SECONDS));
        client().withReadTimeout(Duration.ofMillis(200)).generate(request("q"), DiaryOutput.class);

        assertThat(calls("AI-G1", "http_429")).isEqualTo(2);
        assertThat(calls("AI-G1", "http_402")).isEqualTo(1);
        assertThat(calls("AI-G1", "http_4xx")).isEqualTo(1);
        assertThat(calls("AI-G1", "http_5xx")).isEqualTo(1);
        assertThat(calls("AI-G1", "parse")).isEqualTo(1);
        assertThat(calls("AI-G1", "empty")).isEqualTo(1);
        assertThat(calls("AI-G1", "blocked")).isEqualTo(1);
        assertThat(calls("AI-G1", "ok")).isEqualTo(1);
        assertThat(calls("AI-G1", "timeout")).isEqualTo(1);
        // 꼬리표는 역할과 결과 둘뿐이다 — 세션 · 사용자 · 오류 메시지가 계열을 늘리지 않는다.
        assertThat(meters.find(GeminiApiClient.CALLS_METRIC).counters())
                .allSatisfy(counter -> assertThat(counter.getId().getTags())
                        .extracting(io.micrometer.core.instrument.Tag::getKey).containsExactly("outcome", "role"));
    }

    @Test
    void aConnectionFailureIsCountedApartFromATimeout() throws Exception {
        server.shutdown();

        assertThat(client().attempt(request("q"), DiaryOutput.class, null).retryable()).isTrue();
        assertThat(calls("AI-G1", "io")).isEqualTo(1);
        assertThat(calls("AI-G1", "timeout")).isZero();
    }

    @Test
    void failureLogNamesTheExceptionTypeButNeverQuotesModelOutput() throws Exception {
        // 숫자 자리에 문장이 오면 Jackson 의 오류 메시지가 그 문장을 인용한다. 모델 출력은 사용자 글을 옮긴 것일 수 있다.
        String echoed = "모델이 옮겨 적은 사용자 문장";
        String inner = "{\"emotions\":[{\"intensity\":\"" + echoed + "\"}]}";
        server.enqueue(jsonResponse(mapper.writeValueAsString(Map.of(
                "candidates", List.of(Map.of("content", Map.of("parts", List.of(Map.of("text", inner)))))))));
        var clientLog = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(GeminiApiClient.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        clientLog.addAppender(appender);
        try {
            assertThat(client().generate(request("q"),
                    GeminiStructuredOutputs.GeminiExtraction.class)).isEmpty();
        } finally {
            clientLog.detachAppender(appender);
        }

        assertThat(appender.list).extracting(event -> event.getFormattedMessage())
                .singleElement().asString()
                .doesNotContain(echoed)
                .contains("role=AI-G1", "outcome=parse", "error=InvalidFormatException");
    }

    @Test
    void attemptMarksServerErrorAndTimeoutRetryableButSafetyBlockNot() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(429));
        assertThat(client().attempt(request("q"), DiaryOutput.class, null).retryable()).isTrue();

        server.enqueue(new MockResponse().setResponseCode(400));
        assertThat(client().attempt(request("q"), DiaryOutput.class, null).retryable()).isFalse();

        // 호출별 읽기 한도 — 한도를 넘기면 시간 초과로 다시 불러 볼 만한 실패다.
        server.enqueue(jsonResponse("{}").setHeadersDelay(1, java.util.concurrent.TimeUnit.SECONDS));
        GeminiApiClient.Attempt<DiaryOutput> timedOut = client().withReadTimeout(Duration.ofMillis(200))
                .attempt(request("q"), DiaryOutput.class, null);
        assertThat(timedOut.value()).isEmpty();
        assertThat(timedOut.retryable()).isTrue();

        server.enqueue(jsonResponse(mapper.writeValueAsString(Map.of(
                "candidates", List.of(Map.of("finishReason", "SAFETY"))))));
        GeminiApiClient.Attempt<DiaryOutput> blocked = client().attempt(request("q"), DiaryOutput.class, null);
        assertThat(blocked.value()).isEmpty();
        assertThat(blocked.retryable()).isFalse();
    }

    @Test
    void emotionExtractionSurvivesOneRateLimitResponseOnTheFinalTurn() throws Exception {
        var state = new RetrospectState("extract-retry");
        state.addUserMessage("공원에서 천천히 걸었다.");
        state.turnBudget(TurnBudget.startingNow(Duration.ofSeconds(38)));
        server.enqueue(new MockResponse().setResponseCode(429));
        server.enqueue(structured("{\"events\":[{\"id\":1,\"label\":\"산책\",\"summary\":\"공원을 걸었다\","
                + "\"evidence\":[1]}],\"emotions\":[]}"));
        var extractor = new GeminiEmotionExtractor(client(), new PromptFactory(2000, EmotionPromptVariant.ZERO_SHOT));

        var extraction = extractor.extract(state);

        assertThat(extraction.events()).extracting("summary").containsExactly("공원을 걸었다");
        assertThat(extraction.failed()).isFalse();
        assertThat(server.getRequestCount()).isEqualTo(2);
        assertThat(calls("AI-G1", "http_429")).isEqualTo(1);
        assertThat(calls("AI-G1", "ok")).isEqualTo(1);
    }

    @Test
    void readLimitFollowsTheTimeLeftInTheTurnNotAFixedPerCallValue() {
        var nanos = new java.util.concurrent.atomic.AtomicLong();
        var budget = new TurnBudget(Duration.ofSeconds(38), nanos::get);
        GeminiApiClient client = client(); // 설정된 읽기 한도 5초

        // 남은 시간이 넉넉하면 설정된 읽기 한도가 상한이다.
        assertThat(client.readLimit(budget, 2)).isEqualTo(Duration.ofSeconds(5));
        // 앞 호출들이 30초를 썼다. 남은 8초를 뒤 호출과 나눈다.
        nanos.addAndGet(Duration.ofSeconds(30).toNanos());
        assertThat(client.readLimit(budget, 2)).isEqualTo(Duration.ofSeconds(4));
        assertThat(client.readLimit(budget, 1)).isEqualTo(Duration.ofSeconds(5));
    }

    @Test
    void aCallWithNoTimeLeftIsNotSentAndIsCountedAsSuch() {
        var nanos = new java.util.concurrent.atomic.AtomicLong();
        var budget = new TurnBudget(Duration.ofSeconds(38), nanos::get);
        nanos.addAndGet(Duration.ofSeconds(37).toNanos() + Duration.ofMillis(500).toNanos());

        assertThat(client().generateWithin(budget, 1, request("q"), DiaryOutput.class)).isEmpty();

        assertThat(server.getRequestCount()).isZero();
        assertThat(calls("AI-G1", "no_budget")).isEqualTo(1);
    }

    @Test
    void aRateLimitedCallIsNotRetriedWhenTheTurnCannotAffordThePause() {
        var nanos = new java.util.concurrent.atomic.AtomicLong();
        var budget = new TurnBudget(Duration.ofSeconds(38), nanos::get);
        // 남은 1.5초로 한 번은 부를 수 있지만, 1초 쉬고 다시 부를 시간은 없다.
        nanos.addAndGet(Duration.ofSeconds(36).toNanos() + Duration.ofMillis(500).toNanos());
        server.enqueue(new MockResponse().setResponseCode(429));

        assertThat(client().generateWithin(budget, 1, request("q"), DiaryOutput.class)).isEmpty();

        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    @Test
    void aTimedOutCallIsNotRetriedBecauseItAlreadySpentItsShare() {
        // 남은 5초를 뒤 호출과 나눠 2.5초를 받는다. 그 안에 답이 없으면 한 번으로 끝낸다.
        // 실제 시계로 재므로 단언마다 여유를 1.5초 넘게 둔다 — 느린 CI 에서도 흔들리지 않게.
        var budget = TurnBudget.startingNow(Duration.ofSeconds(5));
        server.enqueue(jsonResponse("{}").setHeadersDelay(4500, java.util.concurrent.TimeUnit.MILLISECONDS));

        long startedAt = System.nanoTime();
        assertThat(client().generateWithin(budget, 2, request("q"), DiaryOutput.class)).isEmpty();

        // 서버가 답하기(4.5초) 전에 제 몫(2.5초)에서 끊었고, 다시 부르지 않았다.
        assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isLessThan(Duration.ofMillis(4500));
        assertThat(server.getRequestCount()).isEqualTo(1);
        assertThat(calls("AI-G1", "timeout")).isEqualTo(1);
        // 뒤 호출을 부를 만큼의 몫(1초 이상)은 남아 있다.
        assertThat(budget.remaining()).isGreaterThan(GeminiApiClient.MIN_READ_TIMEOUT);
    }

    @Test
    void diaryWriterParsesRealStructuredJsonAndPreservesSentencesDespiteParaphrasedEventName() throws Exception {
        var state = new RetrospectState("diary-wire");
        state.events(List.of(new com.momentory.retrospect.domain.ExtractedEvent(4, "산책", "공원을 걸었다", List.of(1))));
        state.addUserMessage("공원에서 천천히 걸었다. 바람이 시원해 기분이 좋았다.");
        String inner = """
                {"corrections":[],"paragraphs":[{"eventId":4,"event":"공원에서 보낸 시간","sentences":[
                "공원에 갔다.","천천히 걸었다.","바람이 불었다.","바람이 시원했다.","기분이 좋았다."]}]}
                """;
        server.enqueue(jsonResponse(mapper.writeValueAsString(Map.of("candidates", List.of(
                Map.of("content", Map.of("parts", List.of(Map.of("text", inner)))))))));
        var writer = new GeminiDiaryWriter(client(), new PromptFactory(2000, EmotionPromptVariant.ZERO_SHOT));
        assertThat(writer.write(state).orElseThrow().diary())
                .isEqualTo("공원에 갔다.\n천천히 걸었다.\n바람이 불었다.\n바람이 시원했다.\n기분이 좋았다.");
        assertThat(server.getRequestCount()).isEqualTo(1);
        var body = mapper.readTree(server.takeRequest().getBody().readUtf8());
        assertThat(body.at("/generationConfig/responseSchema/properties/paragraphs/items/required").toString())
                .contains("eventId");
    }

    private GeminiApiClient client() {
        GeminiApiProperties properties = new GeminiApiProperties(
                server.url("/").toString(), "test-key", "gemini-flash-lite-latest",
                0.7, Duration.ofSeconds(1), Duration.ofSeconds(5), "text-embedding-004");
        RestClient restClient = new GeminiApiClientConfiguration().geminiRestClient(properties, ObservationRegistry.NOOP);
        return new GeminiApiClient(restClient, mapper, events::add, properties, meters);
    }

    /** {@code llm.calls} 카운터에서 그 역할 · 결과로 센 횟수. 없으면 0. */
    private double calls(String role, String outcome) {
        var counter = meters.find(GeminiApiClient.CALLS_METRIC).tags("role", role, "outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }

    private MockResponse structured(String inner) {
        return jsonResponse(mapper.writeValueAsString(Map.of(
                "candidates", List.of(Map.of("content", Map.of("parts", List.of(Map.of("text", inner))))))));
    }

    private LlmRequest request(String user) {
        return LlmRequest.of(new RetrospectState("sess-1"), LlmRole.G1, "시스템 프롬프트", user);
    }

    private MockResponse jsonResponse(String body) {
        return new MockResponse()
                .addHeader("Content-Type", "application/json")
                .setBody(body);
    }
}
