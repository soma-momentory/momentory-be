package com.momentory.retrospect.infrastructure.ai;

import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import com.momentory.retrospect.application.metering.CallLog;
import com.momentory.retrospect.application.metering.LlmCallRecorded;
import com.momentory.retrospect.domain.TurnBudget;
import com.momentory.retrospect.domain.safety.PromptLeakGuard;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * LLM 호출 단일 진입점 — Gemini Developer API {@code generateContent} 직접 호출.
 *
 * <p>원본은 Spring AI {@code ChatClient.responseEntity(Class)} 로 구조화 출력을 받았다.
 * Spring Boot 4.1 은 Spring AI 1.1 과 호환되지 않아, 여기서는 RestClient 로 REST 를 직접
 * 부르고 {@code responseMimeType=application/json} + 손수 만든 {@code responseSchema} 로
 * 구조화 출력을 유도한 뒤 Jackson 으로 {@code parts[0].text} 를 record 로 역직렬화한다.
 *
 * <p>무상태 싱글턴이다. 세션별 로그는 들고 있지 않고 {@link LlmCallRecorded} 이벤트로 던진다.
 *
 * <p>호출이 어떻게 끝났는지는 {@code llm.calls} 카운터에 역할과 결과({@link Outcome})로 센다. 실패해도 예외를
 * 던지지 않고 HTTP 는 200 으로 나가므로, 이 카운터가 없으면 AI 장애가 어떤 지표에도 잡히지 않는다.
 */
@Component
public class GeminiApiClient {

    private static final Logger log = LoggerFactory.getLogger(GeminiApiClient.class);
    private static final String GENERATE_PATH = "/v1beta/models/{model}:generateContent";
    static final String CALLS_METRIC = "llm.calls";
    /** 이보다 짧은 한도로는 불러도 답을 받기 어렵다(평소 응답의 절반이 1.3~1.4초 걸린다). */
    static final Duration MIN_READ_TIMEOUT = Duration.ofSeconds(1);
    static final Duration RETRY_PAUSE = Duration.ofSeconds(1);

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final ApplicationEventPublisher events;
    private final GeminiApiProperties properties;
    private final MeterRegistry meters;

    /** 스프링 밖에서 손으로 만들 때 쓴다(테스트 · 평가 하네스). 카운터는 전역 레지스트리로 간다. */
    public GeminiApiClient(RestClient restClient, ObjectMapper objectMapper, ApplicationEventPublisher events,
            GeminiApiProperties properties) {
        this(restClient, objectMapper, events, properties, Metrics.globalRegistry);
    }

    @Autowired
    public GeminiApiClient(
            @Qualifier("geminiRestClient") RestClient restClient,
            ObjectMapper objectMapper,
            ApplicationEventPublisher events,
            GeminiApiProperties properties,
            MeterRegistry meters) {
        this.restClient = restClient;
        this.objectMapper = objectMapper;
        this.events = events;
        this.properties = properties;
        this.meters = meters;
    }

    /**
     * 구조화 출력을 받아 온다.
     *
     * <p>실패해도 예외를 던지지 않는다 — AI 장애로 회고 대화가 끊기면 안 된다. 호출자는 빈 결과를
     * 받아 PDF 원형 폴백으로 되돌아간다.
     *
     * @return 실패 시 {@link Optional#empty()}
     */
    public <T> Optional<T> generate(LlmRequest request, Class<T> type) {
        return attempt(request, type, GeminiResponseSchemas.forType(type)).value();
    }

    /**
     * 호출 한 번이 어떻게 끝났는가 — 카운터의 {@code outcome} 꼬리표와 실패 로그에 그대로 쓴다. 값의 종류가
     * 고정돼 있어 지표의 계열 수가 늘지 않는다. 402(결제 · 잔액)는 429(한도)와 대응이 달라 따로 센다.
     */
    public enum Outcome {
        OK,
        HTTP_429,
        HTTP_402,
        /** 429 · 402 가 아닌 4xx — 요청이 잘못됐거나 키가 막혔다. */
        HTTP_4XX,
        HTTP_5XX,
        /** 읽기 한도나 연결 한도를 넘겼다. */
        TIMEOUT,
        /** 시간 초과가 아닌 연결 실패. */
        IO,
        /** 안전 필터가 막았거나 시스템 프롬프트가 새어 나와 응답을 버렸다. */
        BLOCKED,
        /** 응답에 구조화 출력이 없다. */
        EMPTY,
        /** 응답을 읽거나 구조화 출력을 객체로 바꾸지 못했다. */
        PARSE,
        ERROR,
        /** 턴 마감까지 남은 시간이 없어 부르지 않았다. */
        NO_BUDGET;

        public String tag() {
            return name().toLowerCase(Locale.ROOT);
        }

        /** 예외에서 결과 종류만 고른다. 메시지는 모델 출력(사용자 글을 옮긴 문장)을 인용할 수 있어 쓰지 않는다. */
        static Outcome of(Exception e) {
            if (e instanceof RestClientResponseException response) {
                int status = response.getStatusCode().value();
                return status == 429 ? HTTP_429 : status == 402 ? HTTP_402 : status >= 500 ? HTTP_5XX : HTTP_4XX;
            }
            if (e instanceof ResourceAccessException) {
                return causedBy(e, HttpTimeoutException.class) ? TIMEOUT : IO;
            }
            return e instanceof RestClientException || causedBy(e, JacksonException.class) ? PARSE : ERROR;
        }

        private static boolean causedBy(Throwable e, Class<? extends Throwable> type) {
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                if (type.isInstance(cause)) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * 한 번 호출한 결과 — 실패면 {@code value} 가 비고 {@code outcome} 이 실패 종류를 알려 준다.
     */
    public record Attempt<T>(Optional<T> value, Outcome outcome) {

        static <T> Attempt<T> failed(Outcome outcome) {
            return new Attempt<>(Optional.empty(), outcome);
        }

        /**
         * 다시 불러 볼 만한 실패(429 · 5xx · 시간 초과 · 연결 실패)인가. 안전 차단 · 유출 · 빈 응답은 다시
         * 불러도 같을 가능성이 커서 false 다.
         */
        public boolean retryable() {
            return outcome == Outcome.HTTP_429 || outcome == Outcome.HTTP_5XX
                    || outcome == Outcome.TIMEOUT || outcome == Outcome.IO;
        }
    }

    /**
     * {@link #generate} 와 같은 호출이지만 응답 스키마를 호출하는 쪽이 넘기고, 재시도 판단에 쓸
     * 실패 종류를 함께 돌려준다. 예외는 던지지 않는다.
     */
    public <T> Attempt<T> attempt(LlmRequest request, Class<T> type, Map<String, Object> schema) {
        Attempt<T> attempt = call(request, type, schema);
        count(request, attempt.outcome());
        return attempt;
    }

    /** 꼬리표는 역할과 결과뿐이다. 세션 · 사용자 · 오류 메시지는 넣지 않는다. */
    private void count(LlmRequest request, Outcome outcome) {
        meters.counter(CALLS_METRIC, "role", request.role().key(), "outcome", outcome.tag()).increment();
    }

    /**
     * 턴 마감 안에서만 기다리는 {@link #generate}. 읽기 한도를 호출마다 고정하지 않고 그때 남은 시간에서 정한다
     * ({@link #readLimit}). 몫이 바닥나면 부르지 않고 빈 결과를 준다 — 호출자는 실패와 같은 대체 경로로 간다.
     *
     * <p>429 · 5xx 면 잠깐 쉬고 한 번 더 부른다. 두 번째 호출의 한도는 그때 남은 시간을 다시 나눈 몫이다. 처음 받은
     * 몫을 넘지 않는다는 보장은 없어서, 실패가 늦게 돌아온 날에는 뒤 호출의 몫이 줄 수 있다(턴 마감은 지켜진다).
     * 시간 초과는 다시 부르지 않는다. 이미 제 몫을 다 썼고, 또 기다리면 뒤 호출의 몫을 더 깎는다.
     */
    public <T> Optional<T> generateWithin(TurnBudget budget, int requiredCallsLeft, LlmRequest request,
            Class<T> type) {
        Map<String, Object> schema = GeminiResponseSchemas.forType(type);
        Attempt<T> first = attemptWithin(budget, requiredCallsLeft, request, type, schema);
        boolean overloaded = first.outcome() == Outcome.HTTP_429 || first.outcome() == Outcome.HTTP_5XX;
        if (!overloaded || readLimit(budget, requiredCallsLeft).minus(RETRY_PAUSE).compareTo(MIN_READ_TIMEOUT) < 0) {
            return first.value();
        }
        try {
            Thread.sleep(RETRY_PAUSE);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
        return attemptWithin(budget, requiredCallsLeft, request, type, schema).value();
    }

    private <T> Attempt<T> attemptWithin(TurnBudget budget, int requiredCallsLeft, LlmRequest request,
            Class<T> type, Map<String, Object> schema) {
        Duration limit = readLimit(budget, requiredCallsLeft);
        if (limit.compareTo(MIN_READ_TIMEOUT) < 0) {
            log.warn("턴 마감까지 남은 시간이 없어 Gemini 를 부르지 않음 role={} session={}",
                    request.role().key(), request.sessionId());
            count(request, Outcome.NO_BUDGET);
            return Attempt.failed(Outcome.NO_BUDGET);
        }
        // ponytail: 호출마다 HttpClient 를 새로 만든다(withReadTimeout). 마지막 턴에 두세 번이라 그대로 둔다.
        // 매 턴 부르는 호출에 쓰게 되면 요청 단위 한도로 바꾼다.
        return withReadTimeout(limit).attempt(request, type, schema);
    }

    /**
     * 이번 호출의 읽기 한도 — 설정된 읽기 한도와, 남은 시간을 남은 필수 호출 수로 나눈 몫 중 작은 값이다.
     * 앞 호출이 빨리 끝난 날에는 넉넉히 기다리고, 느린 날에만 줄어든다.
     */
    Duration readLimit(TurnBudget budget, int requiredCallsLeft) {
        Duration share = budget.share(requiredCallsLeft);
        return share.compareTo(properties.readTimeout()) < 0 ? share : properties.readTimeout();
    }

    private <T> Attempt<T> call(LlmRequest request, Class<T> type, Map<String, Object> schema) {
        long startedAt = System.nanoTime();
        try {
            GeminiResponse response = restClient.post()
                    .uri(GENERATE_PATH, properties.model())
                    .header("x-goog-api-key", properties.apiKey())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(buildBody(request, schema))
                    .retrieve()
                    .body(GeminiResponse.class);

            long elapsedMs = elapsedMillis(startedAt);

            // 출력 재검열(추가 호출 0회) — 생성 응답에 함께 온 안전 등급을 본다. 하드 차단이면
            // 텍스트를 쓰지 않고 폴백(풀 대체)으로 되돌린다. 위기 대화 정상 응답이 확률만 높은
            // 경우는 막지 않는다(GeminiResponse#blockedBySafety 참고).
            if (response != null && response.blockedBySafety()) {
                log.warn("Gemini 응답이 안전 필터에 막힘 role={} session={} reason={}",
                        request.role().key(), request.sessionId(), response.safetyBlockReason());
                return Attempt.failed(Outcome.BLOCKED);
            }

            String text = response == null ? null : response.firstText();
            if (text == null || text.isBlank()) {
                log.warn("Gemini 응답에 구조화 출력이 없음 role={} session={}",
                        request.role().key(), request.sessionId());
                return Attempt.failed(Outcome.EMPTY);
            }
            // 출력 층 유출 검사(추가 호출 0회) — 인젝션이 하드닝을 뚫어 모델이 시스템 프롬프트를
            // 뱉었으면 유저에게 보이지 않고 폴백으로 되돌린다. PromptGuard(입력 층)의 출력 짝.
            if (PromptLeakGuard.leaks(text)) {
                log.warn("Gemini 응답에 시스템 프롬프트 유출 흔적 role={} session={}",
                        request.role().key(), request.sessionId());
                return Attempt.failed(Outcome.BLOCKED);
            }

            T entity = objectMapper.readValue(text, type);
            publish(request, response, elapsedMs);
            return entity == null ? Attempt.failed(Outcome.EMPTY) : new Attempt<>(Optional.of(entity), Outcome.OK);

        } catch (Exception e) {
            Outcome outcome = Outcome.of(e);
            // 예외 메시지는 찍지 않는다 — 역직렬화 오류는 문제가 된 값(모델이 옮긴 사용자 글일 수 있다)을 인용한다.
            log.warn("Gemini 호출 실패 role={} session={} ({}ms) outcome={} error={}",
                    request.role().key(), request.sessionId(), elapsedMillis(startedAt),
                    outcome.tag(), e.getClass().getSimpleName());
            return Attempt.failed(outcome);
        }
    }

    /**
     * 읽기 한도만 다른 같은 클라이언트 — 편지처럼 호출마다 기다릴 수 있는 시간이 다를 때 쓴다.
     * 안전 차단 · 유출 검사 · 사용량 기록은 그대로 거친다.
     */
    public GeminiApiClient withReadTimeout(Duration readTimeout) {
        RestClient client = restClient.mutate()
                .requestFactory(GeminiApiClientConfiguration.requestFactory(
                        properties.connectTimeout(), readTimeout))
                .build();
        return new GeminiApiClient(client, objectMapper, events, properties, meters);
    }

    /**
     * 모델 · 온도만 다른 같은 클라이언트 — 편지 판정자 · 검증기처럼 생성기와 다른 모델로, 같은 입력에 같은 답을
     * 내도록 낮은 온도로 불러야 할 때 쓴다. 모델이 비어 있으면 지금 모델 그대로다. 안전 차단 · 유출 검사 ·
     * 사용량 기록은 그대로 거친다.
     */
    public GeminiApiClient withModel(String model, double temperature) {
        GeminiApiProperties p = properties;
        String chosen = model == null || model.isBlank() ? p.model() : model;
        return new GeminiApiClient(restClient, objectMapper, events, new GeminiApiProperties(p.baseUrl(), p.apiKey(),
                chosen, temperature, p.connectTimeout(), p.readTimeout(), p.embeddingModel()), meters);
    }

    private Map<String, Object> buildBody(LlmRequest request, Map<String, Object> schema) {
        Map<String, Object> generationConfig = new java.util.LinkedHashMap<>();
        generationConfig.put("temperature", properties.temperature());
        generationConfig.put("responseMimeType", "application/json");
        if (schema != null) {
            generationConfig.put("responseSchema", schema);
        }
        return Map.of(
                "systemInstruction", Map.of("parts", List.of(Map.of("text", request.system()))),
                "contents", List.of(Map.of(
                        "role", "user",
                        "parts", List.of(Map.of("text", request.user())))),
                "generationConfig", generationConfig);
    }

    private void publish(LlmRequest request, GeminiResponse response, long elapsedMs) {
        GeminiResponse.UsageMetadata usage = response == null ? null : response.usageMetadata();
        CallLog callLog = new CallLog(
                request.role().key(),
                resolveModel(response),
                request.phase(),
                intOf(usage == null ? null : usage.promptTokenCount()),
                intOf(usage == null ? null : usage.candidatesTokenCount()),
                intOf(usage == null ? null : usage.cachedContentTokenCount()),
                elapsedMs,
                false);
        events.publishEvent(new LlmCallRecorded(request.sessionId(), callLog));
    }

    private String resolveModel(GeminiResponse response) {
        if (response != null && response.modelVersion() != null
                && !response.modelVersion().isBlank()) {
            return response.modelVersion();
        }
        return properties.model();
    }

    private static int intOf(Integer value) {
        return value == null ? 0 : value;
    }

    private static long elapsedMillis(long startedAtNanos) {
        return (System.nanoTime() - startedAtNanos) / 1_000_000L;
    }
}
