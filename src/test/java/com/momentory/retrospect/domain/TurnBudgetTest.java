package com.momentory.retrospect.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 턴 시간 예산 — 시계를 주입해 실제로 기다리지 않고 본다. */
class TurnBudgetTest {

    private final AtomicLong nanos = new AtomicLong(1_000);
    private final TurnBudget budget = new TurnBudget(Duration.ofSeconds(38), nanos::get);

    private void pass(Duration elapsed) {
        nanos.addAndGet(elapsed.toNanos());
    }

    @Test
    @DisplayName("대화 턴이 빨리 끝난 날에는 감정 추출과 일기 쓰기가 넉넉한 몫을 받는다")
    void laterCallsGetMoreWhenEarlierCallsWereFast() {
        pass(Duration.ofSeconds(2));

        assertThat(budget.share(2)).isEqualTo(Duration.ofSeconds(18));
        pass(Duration.ofSeconds(3));
        assertThat(budget.share(1)).isEqualTo(Duration.ofSeconds(33));
    }

    @Test
    @DisplayName("대화 턴이 느렸던 날에는 몫이 줄지만, 뒤 호출의 몫은 남는다")
    void laterCallsShrinkOnASlowDayButKeepAShare() {
        pass(Duration.ofSeconds(20));

        assertThat(budget.share(2)).isEqualTo(Duration.ofSeconds(9));
        // 추출이 제 몫을 다 쓰고 실패해도 일기 쓰기에 9초가 남는다.
        pass(Duration.ofSeconds(9));
        assertThat(budget.share(1)).isEqualTo(Duration.ofSeconds(9));
    }

    @Test
    @DisplayName("마감이 지나면 남은 시간은 음수가 아니라 0이다")
    void remainingNeverGoesBelowZero() {
        pass(Duration.ofSeconds(50));

        assertThat(budget.remaining()).isEqualTo(Duration.ZERO);
        assertThat(budget.share(2)).isEqualTo(Duration.ZERO);
    }
}
