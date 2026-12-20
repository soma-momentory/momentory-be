package com.momentory.retrospect.infrastructure.ai;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.springframework.stereotype.Component;

import com.momentory.retrospect.domain.Emotion;
import com.momentory.retrospect.domain.EmotionPhase;
import com.momentory.retrospect.domain.ExtractedEmotion;
import com.momentory.retrospect.domain.ExtractedEvent;
import com.momentory.retrospect.domain.RetrospectState;
import com.momentory.retrospect.domain.TurnBudget;
import com.momentory.retrospect.domain.assistant.EmotionExtraction;
import com.momentory.retrospect.domain.assistant.EmotionExtractor;
import com.momentory.retrospect.infrastructure.ai.GeminiStructuredOutputs.GeminiEmotion;
import com.momentory.retrospect.infrastructure.ai.GeminiStructuredOutputs.GeminiEvent;
import com.momentory.retrospect.infrastructure.ai.GeminiStructuredOutputs.GeminiExtraction;

/**
 * 추출 어댑터 — 일기 작성 끝에 대화 전체를 근거로 <b>한 번(G1)</b> 호출해 사건(≤2)과 감정을
 * 함께 받는다 (모델 비교 계획 §3.1, §3.4). 실패하면 빈 결과.
 *
 * <p>모델 출력을 그대로 믿지 않고 어댑터에서 정리한다:
 * <ul>
 *   <li>사건은 요약이 있는 것만 남기고, 그중 감정이 붙은 사건·사용자 턴 수·첫 언급 순으로 최대 {@link RetrospectState#MAX_EVENTS}개
 *       고른다 — 모델에는 대화에 나온 사건을 모두 뽑게 하고 서버가 고른다. 고른 사건은 대화에 나온 순서를 지킨다.</li>
 *   <li>고르지 않은 사건에 붙은 감정은 버리지 않고 {@code eventId} 만 비운다 — 그날 느낀 감정이기 때문이다.</li>
 *   <li>감정의 {@code normalized}·{@code phase} 는 모르는 값이면 null(도메인 타입으로만 매핑).</li>
 *   <li>{@code eventId} 가 실제 사건 id 를 가리키지 않으면 null 로 떨군다 — 유령 참조를 남기면
 *       채점에서 사건 귀속(Event Attribution)이 오염된다.</li>
 * </ul>
 *
 * <p>향후 전용 감정 분류 모델로 교체할 자리 — 대화 엔진은 이 경계만 안다.
 */
@Component
public class GeminiEmotionExtractor implements EmotionExtractor {

    private final GeminiApiClient llm;
    private final PromptFactory prompts;

    public GeminiEmotionExtractor(GeminiApiClient llm, PromptFactory prompts) {
        this.llm = llm;
        this.prompts = prompts;
    }

    @Override
    public EmotionExtraction extract(RetrospectState state) {
        LlmRequest request = LlmRequest.of(state, LlmRole.G1, prompts.system(),
                prompts.emotionExtractPrompt(state));
        // 회고의 마지막 턴에서는 뒤에 일기 쓰기가 남아 있다. 남은 시간의 절반까지만 기다린다.
        TurnBudget budget = state.turnBudget();
        GeminiExtraction raw = (budget == null ? llm.generate(request, GeminiExtraction.class)
                : llm.generateWithin(budget, 2, request, GeminiExtraction.class)).orElse(null);
        if (raw == null) {
            return EmotionExtraction.empty();
        }
        // 모델이 준 사건 번호 → 저장할 사건 번호. 감정이 가리키는 번호도 이 표로 옮긴다.
        Map<Integer, Integer> eventIds = new HashMap<>();
        List<ExtractedEvent> all = toEvents(raw.events(), eventIds);
        List<ExtractedEvent> events = pickForDiary(all, toEmotions(raw.emotions(), eventIds));
        // 일기에 담지 않는 사건을 가리키던 감정은 사건 없는 감정으로 남긴다.
        eventIds.values().retainAll(events.stream().map(ExtractedEvent::id).collect(Collectors.toSet()));
        return new EmotionExtraction(events, toEmotions(raw.emotions(), eventIds),
                Emotion.fromKey(raw.inferredEmotion()).orElse(null));
    }

    /** 일기에 담을 사건 — 감정 여부 → 사용자 턴 수(중복 없는 근거 발화 수) → 첫 언급 순으로 고른다. 본문은 대화 순서를 유지한다. */
    static List<ExtractedEvent> pickForDiary(List<ExtractedEvent> events, List<ExtractedEmotion> emotions) {
        if (events.size() <= RetrospectState.MAX_EVENTS) {
            return events;
        }
        Set<Integer> felt = emotions.stream().map(ExtractedEmotion::eventId).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        List<ExtractedEvent> ranked = new ArrayList<>(events);
        ranked.sort(Comparator.comparing((ExtractedEvent e) -> !felt.contains(e.id()))
                .thenComparing(Comparator.comparingInt((ExtractedEvent e) -> e.evidence().size()).reversed())
                .thenComparingInt(e -> e.evidence().isEmpty() ? Integer.MAX_VALUE : e.evidence().getFirst()));
        Set<ExtractedEvent> picked = Set.copyOf(ranked.subList(0, RetrospectState.MAX_EVENTS));
        return events.stream().filter(picked::contains).toList();
    }

    /**
     * 사건 번호는 모델이 매긴다. 1부터 순서대로 매기라고 부탁하지만 응답 스키마가 강제하지는 못해서, 번호가 1보다
     * 작거나 겹치거나 건너뛴 채로 올 수 있다. 그대로 저장하면 일기를 읽을 때 번호 검사에 걸려 그 사용자의 일기
     * 조회가 통째로 실패한다. 그래서 순서가 어긋난 출력은 여기서 1부터 다시 매기고, 옛 번호가 어느 새 번호가
     * 됐는지를 {@code eventIds} 에 적는다. 1부터 순서대로 온 출력은 번호를 건드리지 않는다.
     */
    private static List<ExtractedEvent> toEvents(List<GeminiEvent> raw, Map<Integer, Integer> eventIds) {
        if (raw == null) {
            return List.of();
        }
        List<GeminiEvent> given = raw.stream().filter(Objects::nonNull).toList();
        boolean numberedInOrder = IntStream.range(0, given.size())
                .allMatch(i -> Integer.valueOf(i + 1).equals(given.get(i).id()));
        List<ExtractedEvent> events = new ArrayList<>();
        for (GeminiEvent e : given) {
            if (e.summary() == null || e.summary().isBlank()) {
                continue;
            }
            // 순서대로 온 번호는 그대로 쓴다(요약이 비어 빠진 사건의 번호도 메우지 않는다). 아니면 남는 순서대로 매긴다.
            int id = numberedInOrder ? e.id() : events.size() + 1;
            // 번호가 없던 사건은 순서 번호로 찾게 하고, 겹친 번호는 먼저 나온 사건이 갖는다.
            eventIds.putIfAbsent(e.id() == null ? id : e.id(), id);
            events.add(new ExtractedEvent(id, e.label(), e.summary(), e.evidence()));
        }
        return events;
    }

    private static List<ExtractedEmotion> toEmotions(List<GeminiEmotion> raw, Map<Integer, Integer> eventIds) {
        if (raw == null) {
            return List.of();
        }
        List<ExtractedEmotion> emotions = new ArrayList<>();
        for (GeminiEmotion e : raw) {
            if (e == null) {
                continue;
            }
            Emotion normalized = Emotion.fromKey(e.normalized()).orElse(null);
            // 12종으로 못 맞추는 감정은 버린다 — 화면 후보·일기 태그·채점 어디서도 쓰지 못하면서
            // emotions 를 비지 않게 만들어 추론 감정(inferredEmotion)까지 함께 죽인다.
            if (normalized == null) {
                continue;
            }
            // 대응하는 사건이 없는 번호(모델이 지어낸 번호, 일기에 담지 않는 사건)는 사건 없는 감정이 된다.
            Integer eventId = eventIds.get(e.eventId());
            emotions.add(new ExtractedEmotion(
                    eventId,
                    e.raw(),
                    normalized,
                    e.intensity(),
                    EmotionPhase.fromKey(e.phase()).orElse(null),
                    e.evidence(),
                    e.evidenceIds()));
        }
        return emotions;
    }
}
