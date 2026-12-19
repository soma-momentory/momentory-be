package com.momentory.retrospect.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class RetrospectServiceTurnDeadlineTest {

    @Test
    @DisplayName("턴 마감 설정이 없거나 0 이하이면 기본 마감 38초를 쓴다")
    void aMissingOrNonPositiveDeadlineFallsBackToTheDefault() {
        assertThat(RetrospectService.turnDeadlineOrDefault(null)).isEqualTo(Duration.ofSeconds(38));
        assertThat(RetrospectService.turnDeadlineOrDefault(Duration.ZERO)).isEqualTo(Duration.ofSeconds(38));
        assertThat(RetrospectService.turnDeadlineOrDefault(Duration.ofSeconds(-5))).isEqualTo(Duration.ofSeconds(38));
    }

    @Test
    @DisplayName("0보다 큰 턴 마감 설정은 그대로 쓴다")
    void aPositiveDeadlineIsKept() {
        assertThat(RetrospectService.turnDeadlineOrDefault(Duration.ofSeconds(20))).isEqualTo(Duration.ofSeconds(20));
    }
}
