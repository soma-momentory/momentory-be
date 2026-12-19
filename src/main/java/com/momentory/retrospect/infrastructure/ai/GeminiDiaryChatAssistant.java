package com.momentory.retrospect.infrastructure.ai;

import java.util.Optional;
import java.time.Duration;

import org.springframework.stereotype.Component;

import com.momentory.retrospect.domain.RetrospectState;
import com.momentory.retrospect.domain.assistant.DiaryChatAssistant;
import com.momentory.retrospect.domain.assistant.DiaryTurn;

/**
 * 일기 작성 턴 어댑터 — 한 번의 Gemini(G2) 호출로 슬롯 추출 + 다음 질문을 받는다.
 * 일시적인 실패에는 한 번 재시도한다. 두 번 모두 실패하면 empty로 엔진의 맥락 공감에 맡긴다.
 */
@Component
public class GeminiDiaryChatAssistant implements DiaryChatAssistant {

    static final Duration TURN_TIMEOUT = Duration.ofSeconds(8);
    private final GeminiApiClient llm;
    private final PromptFactory prompts;

    public GeminiDiaryChatAssistant(GeminiApiClient llm, PromptFactory prompts) {
        // G2의 읽기 대기는 고정한다. 마지막 턴의 G1·G4는 턴 마감까지 남은 시간을 나눠 쓴다(TurnBudget).
        this.llm = llm.withReadTimeout(TURN_TIMEOUT);
        this.prompts = prompts;
    }

    @Override
    public Optional<DiaryTurn> turn(RetrospectState state, String userText) {
        LlmRequest request = LlmRequest.of(state, LlmRole.G2, prompts.system(),
                prompts.diaryTurnPrompt(state, userText));
        var schema = GeminiResponseSchemas.forType(DiaryTurn.class);
        var first = llm.attempt(request, DiaryTurn.class, schema);
        if (first.value().isPresent() || !first.retryable()) {
            return first.value();
        }
        try {
            Thread.sleep(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
        return llm.attempt(request, DiaryTurn.class, schema).value();
    }

    /** 한 번만 부른다 — 실패하면 엔진이 사용자의 답을 그대로 남기므로 재시도로 기다리게 하지 않는다. */
    @Override
    public Optional<String> summarizeReflection(RetrospectState state, String actionTitle, String userText) {
        LlmRequest request = LlmRequest.of(state, LlmRole.G2, prompts.reflectionSummarySystem(),
                prompts.reflectionSummaryPrompt(actionTitle, userText));
        return llm.attempt(request, ReflectionSummary.class,
                GeminiResponseSchemas.forType(ReflectionSummary.class)).value()
                .map(ReflectionSummary::summary)
                .filter(summary -> summary != null && !summary.isBlank())
                .map(String::strip);
    }
}
