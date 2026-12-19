package com.momentory.retrospect.domain;

import java.time.Duration;
import java.util.function.LongSupplier;

/**
 * 한 턴이 AI 를 기다릴 수 있는 시간 — 요청을 받은 때부터 마감까지다.
 *
 * <p>마지막 턴은 AI 를 여러 번 이어 부른다. 호출마다 한도를 따로 고정하면 합이 앱의 요청 한도를 넘거나(느린 날),
 * 넘지 않게 줄이면 여유가 있는 날에도 일찍 포기한다. 그래서 한도를 호출이 아니라 턴에 두고, 각 호출은 그때
 * 남은 시간에서 제 몫을 받는다. 앞 호출이 빨리 끝난 날에는 뒤 호출이 넉넉히 기다리고, 느린 날에만 줄어든다.
 */
public final class TurnBudget {

    private final LongSupplier nanoClock;
    private final long deadlineNanos;

    public static TurnBudget startingNow(Duration limit) {
        return new TurnBudget(limit, System::nanoTime);
    }

    /** 시계를 받는다 — 테스트가 실제로 기다리지 않고 시간을 흘려보낸다. */
    public TurnBudget(Duration limit, LongSupplier nanoClock) {
        this.nanoClock = nanoClock;
        this.deadlineNanos = nanoClock.getAsLong() + limit.toNanos();
    }

    /** 마감까지 남은 시간. 마감이 지났으면 0이다. */
    public Duration remaining() {
        return Duration.ofNanos(Math.max(0, deadlineNanos - nanoClock.getAsLong()));
    }

    /**
     * 꼭 불러야 하는 호출이 {@code requiredCallsLeft} 번 남았을 때 이번 호출이 쓸 수 있는 몫 — 남은 시간을
     * 고르게 나눈다. 뒤 호출의 몫을 남겨 두어야 앞 호출 하나가 턴의 시간을 다 쓰지 못한다.
     */
    public Duration share(int requiredCallsLeft) {
        return remaining().dividedBy(Math.max(1, requiredCallsLeft));
    }
}
