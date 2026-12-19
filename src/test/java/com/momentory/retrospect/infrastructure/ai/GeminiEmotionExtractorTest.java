package com.momentory.retrospect.infrastructure.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.momentory.retrospect.domain.Emotion;
import com.momentory.retrospect.domain.EmotionPhase;
import com.momentory.retrospect.domain.RetrospectState;
import com.momentory.retrospect.domain.assistant.EmotionExtraction;
import com.momentory.retrospect.infrastructure.ai.GeminiStructuredOutputs.GeminiEmotion;
import com.momentory.retrospect.infrastructure.ai.GeminiStructuredOutputs.GeminiEvent;
import com.momentory.retrospect.infrastructure.ai.GeminiStructuredOutputs.GeminiExtraction;

/**
 * 감정 추출 어댑터 — 모델 출력을 그대로 믿지 않고 정리하는 부분을 검증한다 (모델 비교 계획 §3.1).
 */
class GeminiEmotionExtractorTest {

    private final GeminiApiClient llm = mock(GeminiApiClient.class);
    private final GeminiEmotionExtractor extractor =
            new GeminiEmotionExtractor(llm, new PromptFactory(2000, EmotionPromptVariant.ZERO_SHOT));

    private static RetrospectState state() {
        RetrospectState state = new RetrospectState("sess-1");
        state.addUserMessage("오늘 발표에서 말이 막혔어요");
        return state;
    }

    private void respond(GeminiExtraction extraction) {
        when(llm.generate(any(), eq(GeminiExtraction.class))).thenReturn(Optional.of(extraction));
    }

    @Test
    void emotionalEventsBeatMoreFrequentlyDiscussedNeutralEvents() {
        var events = List.of(event(1, 1, 2, 3, 4), event(2, 5), event(3, 6));
        assertThat(GeminiEmotionExtractor.pickForDiary(events, List.of(emotion(2), emotion(3))))
                .extracting("id").containsExactly(2, 3);
    }

    @Test
    void moreUserTurnsWinWhenEventsHaveTheSameEmotionPriority() {
        var events = List.of(event(1, 1), event(2, 2, 3), event(3, 4, 5, 6));
        assertThat(GeminiEmotionExtractor.pickForDiary(events, List.of(emotion(1), emotion(2), emotion(3))))
                .extracting("id").containsExactly(2, 3);
        assertThat(GeminiEmotionExtractor.pickForDiary(events, List.of()))
                .extracting("id").containsExactly(2, 3);
    }

    @Test
    void earliestEvidenceBreaksTiesInsteadOfTheModelsArrayOrder() {
        var events = List.of(event(1, 9), event(2, 1), event(3, 4));
        assertThat(GeminiEmotionExtractor.pickForDiary(events, List.of(emotion(1), emotion(2), emotion(3))))
                .extracting("id").containsExactly(2, 3);
    }

    @Test
    void duplicateEvidenceDoesNotInflateAnEventsTurnCount() {
        var events = List.of(event(1, 4, 5), event(2, 2, 2, 0, -1), event(3, 3));
        assertThat(GeminiEmotionExtractor.pickForDiary(events, List.of()))
                .extracting("id").containsExactly(1, 2);
    }

    private static com.momentory.retrospect.domain.ExtractedEvent event(int id, Integer... evidence) {
        return new com.momentory.retrospect.domain.ExtractedEvent(id, "사건" + id, "사건 요약" + id, List.of(evidence));
    }

    private static com.momentory.retrospect.domain.ExtractedEmotion emotion(int eventId) {
        return new com.momentory.retrospect.domain.ExtractedEmotion(eventId, "기뻤다", Emotion.JOY, null, null, "기뻤다", List.of());
    }

    @Test
    @DisplayName("회고의 마지막 턴에서는 뒤에 남은 일기 쓰기 몫을 남기고 턴 예산 안에서 부른다")
    void usesTheTurnBudgetAndLeavesAShareForTheDiaryWriter() {
        RetrospectState state = state();
        var budget = com.momentory.retrospect.domain.TurnBudget.startingNow(java.time.Duration.ofSeconds(38));
        state.turnBudget(budget);
        when(llm.generateWithin(eq(budget), eq(2), any(), eq(GeminiExtraction.class)))
                .thenReturn(Optional.of(new GeminiExtraction(
                        List.of(new GeminiEvent(1, "발표", "발표에서 말이 막힘", List.of(1))), List.of(), null)));

        assertThat(extractor.extract(state).events()).hasSize(1);
        org.mockito.Mockito.verify(llm, org.mockito.Mockito.never()).generate(any(), any());
    }

    @Test
    @DisplayName("추출 실패는 뽑을 것이 없던 빈 결과와 구분된다")
    void aFailedExtractionIsToldApartFromAnEmptyOne() {
        when(llm.generate(any(), eq(GeminiExtraction.class))).thenReturn(Optional.empty());
        assertThat(extractor.extract(state()).failed()).isTrue();

        respond(new GeminiExtraction(List.of(), List.of(), null));
        assertThat(extractor.extract(state()).failed()).isFalse();
    }

    @Test
    @DisplayName("사건·감정을 도메인 타입으로 매핑한다")
    void mapsToDomainTypes() {
        respond(new GeminiExtraction(
                List.of(new GeminiEvent(1, "발표", "발표에서 말이 막힘", List.of(1))),
                List.of(new GeminiEmotion(1, "너무 불안했어요", "anxious", 3, "before",
                        "준비가 부족했어요", List.of(1))),
                null));

        EmotionExtraction result = extractor.extract(state());

        assertThat(result.events()).hasSize(1);
        assertThat(result.events().get(0).summary()).isEqualTo("발표에서 말이 막힘");
        assertThat(result.emotions()).hasSize(1);
        assertThat(result.emotions().get(0).normalized()).isEqualTo(Emotion.ANXIOUS);
        assertThat(result.emotions().get(0).phase()).isEqualTo(EmotionPhase.BEFORE);
        assertThat(result.emotions().get(0).intensity()).isEqualTo(3);
    }

    @Test
    @DisplayName("실제 사건을 가리키지 않는 eventId 는 떨군다 — 유령 참조는 사건 귀속 채점을 오염시킨다")
    void dropsDanglingEventId() {
        respond(new GeminiExtraction(
                List.of(new GeminiEvent(1, "발표", "발표에서 말이 막힘", List.of(1))),
                List.of(new GeminiEmotion(7, "불안했어요", "anxious", 2, "now", "불안해요",
                        List.of(1))),
                null));

        EmotionExtraction result = extractor.extract(state());

        assertThat(result.emotions().get(0).eventId()).isNull();
        assertThat(result.emotions().get(0).normalized()).isEqualTo(Emotion.ANXIOUS);
    }

    @Test
    @DisplayName("모델이 사건 번호를 겹치게 주면 1부터 다시 매기고, 겹친 번호를 가리키던 감정은 먼저 나온 사건에 붙인다")
    void renumbersDuplicateEventIds() {
        respond(new GeminiExtraction(
                List.of(new GeminiEvent(1, "발표", "발표에서 말이 막힘", List.of(1)),
                        new GeminiEvent(1, "다툼", "친구와 다툼", List.of(2))),
                List.of(new GeminiEmotion(1, "떨렸어", "anxious", 2, "during", "떨렸어", List.of(1))),
                null));

        EmotionExtraction result = extractor.extract(state());

        assertThat(result.events()).extracting("id").containsExactly(1, 2);
        assertThat(result.events()).extracting("summary").containsExactly("발표에서 말이 막힘", "친구와 다툼");
        assertThat(result.emotions()).extracting("eventId").containsExactly(1);
    }

    @Test
    @DisplayName("모델이 사건 번호를 0이나 음수로 주면 1부터 다시 매기고, 감정이 가리키는 번호도 함께 옮긴다")
    void renumbersZeroAndNegativeEventIds() {
        respond(new GeminiExtraction(
                List.of(new GeminiEvent(0, "발표", "발표에서 말이 막힘", List.of(1)),
                        new GeminiEvent(-3, "다툼", "친구와 다툼", List.of(2))),
                List.of(new GeminiEmotion(-3, "서운했어", "sad", 2, "after", "서운했어", List.of(2)),
                        new GeminiEmotion(0, "떨렸어", "anxious", 2, "during", "떨렸어", List.of(1)),
                        new GeminiEmotion(1, "개운했어", "calm", 1, "after", "개운했어", List.of(1))),
                null));

        EmotionExtraction result = extractor.extract(state());

        assertThat(result.events()).extracting("id").containsExactly(1, 2);
        // 0번은 1번으로, -3번은 2번으로 옮겨 간다. 모델이 준 적 없는 1번을 가리킨 감정은 사건 없이 남는다.
        assertThat(result.emotions()).extracting("eventId").containsExactly(2, 1, null);
    }

    @Test
    @DisplayName("모델이 사건 번호를 건너뛰면 1부터 다시 매기고, 없는 번호를 가리킨 감정은 사건 없이 남긴다")
    void renumbersSkippedEventIds() {
        respond(new GeminiExtraction(
                List.of(new GeminiEvent(1, "발표", "발표에서 말이 막힘", List.of(1)),
                        new GeminiEvent(3, "다툼", "친구와 다툼", List.of(2))),
                List.of(new GeminiEmotion(3, "서운했어", "sad", 2, "after", "서운했어", List.of(2)),
                        new GeminiEmotion(2, "떨렸어", "anxious", 2, "during", "떨렸어", List.of(1))),
                null));

        EmotionExtraction result = extractor.extract(state());

        assertThat(result.events()).extracting("id").containsExactly(1, 2);
        assertThat(result.emotions()).extracting("eventId").containsExactly(2, null);
    }

    @Test
    @DisplayName("모델이 1부터 순서대로 매긴 번호는 그대로 둔다 — 요약이 비어 빠진 사건의 번호도 메우지 않는다")
    void keepsEventIdsTheModelNumberedInOrder() {
        respond(new GeminiExtraction(
                List.of(new GeminiEvent(1, "발표", "발표에서 말이 막힘", List.of(1)),
                        new GeminiEvent(2, "빈 사건", "  ", List.of(2)),
                        new GeminiEvent(3, "다툼", "친구와 다툼", List.of(3))),
                List.of(new GeminiEmotion(3, "서운했어", "sad", 2, "after", "서운했어", List.of(3)),
                        new GeminiEmotion(2, "떨렸어", "anxious", 2, "during", "떨렸어", List.of(2))),
                null));

        EmotionExtraction result = extractor.extract(state());

        assertThat(result.events()).isEqualTo(List.of(
                new com.momentory.retrospect.domain.ExtractedEvent(1, "발표", "발표에서 말이 막힘", List.of(1)),
                new com.momentory.retrospect.domain.ExtractedEvent(3, "다툼", "친구와 다툼", List.of(3))));
        assertThat(result.emotions()).extracting("eventId").containsExactly(3, null);
    }

    @Test
    @DisplayName("일기에는 감정이 붙은 사건을 먼저 담고, 고른 사건은 대화 순서를 지킨다")
    void picksEventsWithEmotionsFirst() {
        respond(new GeminiExtraction(
                List.of(new GeminiEvent(1, "산책", "아침 산책", List.of(1)),
                        new GeminiEvent(2, "발표", "발표에서 말이 막힘", List.of(2)),
                        new GeminiEvent(3, "점심", "점심을 먹음", List.of(3)),
                        new GeminiEvent(4, "다툼", "친구와 다툼", List.of(4))),
                List.of(new GeminiEmotion(4, "서운했어", "sad", 2, "after", "서운했어", List.of(4)),
                        new GeminiEmotion(2, "떨렸어", "anxious", 2, "during", "떨렸어", List.of(2))),
                null));

        EmotionExtraction result = extractor.extract(state());

        assertThat(result.events()).extracting("summary").containsExactly("발표에서 말이 막힘", "친구와 다툼");
        assertThat(result.emotions()).extracting("eventId").containsExactly(4, 2);
    }

    @Test
    @DisplayName("감정이 붙은 사건이 셋 이상이면 대화 순서대로 둘을 담고, 빠진 사건의 감정은 사건 없이 남긴다")
    void keepsEmotionsOfEventsLeftOutOfTheDiary() {
        respond(new GeminiExtraction(
                List.of(new GeminiEvent(1, "발표", "발표에서 말이 막힘", List.of(1)),
                        new GeminiEvent(2, "다툼", "친구와 다툼", List.of(2)),
                        new GeminiEvent(3, "산책", "저녁 산책", List.of(3))),
                List.of(new GeminiEmotion(1, "떨렸어", "anxious", 2, "during", "떨렸어", List.of(1)),
                        new GeminiEmotion(2, "서운했어", "sad", 2, "after", "서운했어", List.of(2)),
                        new GeminiEmotion(3, "개운했어", "calm", 1, "after", "개운했어", List.of(3))),
                null));

        EmotionExtraction result = extractor.extract(state());

        assertThat(result.events()).extracting("summary").containsExactly("발표에서 말이 막힘", "친구와 다툼");
        assertThat(result.emotions()).extracting("eventId").containsExactly(1, 2, null);
    }

    @Test
    @DisplayName("사건은 상한 2개까지만 남기고, 요약 없는 사건은 버린다 — 감정이 없으면 대화 순서대로")
    void capsAndFiltersEvents() {
        respond(new GeminiExtraction(
                List.of(new GeminiEvent(1, "발표", "발표에서 말이 막힘", List.of(1)),
                        new GeminiEvent(2, "빈 사건", "  ", List.of(2)),
                        new GeminiEvent(3, "다툼", "친구와 다툼", List.of(3)),
                        new GeminiEvent(4, "산책", "저녁 산책", List.of(4))),
                List.of(),
                null));

        EmotionExtraction result = extractor.extract(state());

        assertThat(result.events()).hasSize(RetrospectState.MAX_EVENTS);
        assertThat(result.events()).extracting("summary")
                .containsExactly("발표에서 말이 막힘", "친구와 다툼");
    }

    @Test
    @DisplayName("모르는 감정 키는 받지 않고 버린다 — 고정 10종 밖은 화면·태그 어디서도 못 쓴다")
    void dropsEmotionWithUnknownKey() {
        respond(new GeminiExtraction(
                List.of(),
                List.of(new GeminiEmotion(null, "설렜어요", "excited", 2, "now", "설렜어요",
                        List.of(1))),
                null));

        assertThat(extractor.extract(state()).emotions()).isEmpty();
    }

    @Test
    @DisplayName("감정 키는 알아도 시점이 10종 밖이면 시점만 null 로 둔다")
    void unknownPhaseBecomesNull() {
        respond(new GeminiExtraction(
                List.of(),
                List.of(new GeminiEmotion(null, "불안했어요", "anxious", 2, "someday", "불안했어요",
                        List.of(1))),
                null));

        EmotionExtraction result = extractor.extract(state());

        assertThat(result.emotions().get(0).normalized()).isEqualTo(Emotion.ANXIOUS);
        assertThat(result.emotions().get(0).phase()).isNull();
    }

    @Test
    @DisplayName("10종 밖 감정만 나오면 추론 감정이 살아난다 — 유령 항목이 추론을 죽이면 안 된다")
    void offTaxonomyEmotionDoesNotSuppressInference() {
        respond(new GeminiExtraction(
                List.of(new GeminiEvent(1, "업무", "회의와 자료 정리", List.of(1))),
                List.of(new GeminiEmotion(1, "설렜어요", "excited", 2, "now", "설렜어요", List.of(1))),
                "calm"));

        EmotionExtraction result = extractor.extract(state());

        assertThat(result.emotions()).isEmpty();
        assertThat(result.inferredEmotion()).isEqualTo(Emotion.CALM);
    }

    @Test
    @DisplayName("호출이 실패하면 빈 결과를 준다 — 대화를 끊지 않는다")
    void emptyOnFailure() {
        when(llm.generate(any(), eq(GeminiExtraction.class))).thenReturn(Optional.empty());

        EmotionExtraction result = extractor.extract(state());

        assertThat(result.events()).isEmpty();
        assertThat(result.emotions()).isEmpty();
    }


    @Test
    @DisplayName("감정이 없을 때만 추론 감정을 받는다 — 화면 후보용이지 추출 결과가 아니다")
    void keepsInferredEmotionOnlyWhenNoneExtracted() {
        respond(new GeminiExtraction(
                List.of(new GeminiEvent(1, "업무", "회의와 자료 정리", List.of(1))),
                List.of(),
                "calm"));

        EmotionExtraction result = extractor.extract(state());

        assertThat(result.emotions()).isEmpty();
        assertThat(result.inferredEmotion()).isEqualTo(Emotion.CALM);
    }

    @Test
    @DisplayName("뽑은 감정이 있으면 추론 감정은 버린다 — 둘이 함께 있을 이유가 없다")
    void dropsInferredEmotionWhenEmotionsExist() {
        respond(new GeminiExtraction(
                List.of(new GeminiEvent(1, "발표", "발표에서 말이 막힘", List.of(1))),
                List.of(new GeminiEmotion(1, "불안했어요", "anxious", 3, "during", "불안해요",
                        List.of(1))),
                "calm"));

        assertThat(extractor.extract(state()).inferredEmotion()).isNull();
    }
}
