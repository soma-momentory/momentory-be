package com.momentory.letter.application;

import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PreDestroy;

/**
 * 편지 생성 전용의 작은 실행기 — 지금 서버에 다른 비동기 처리가 없어 편지 몫만 따로 둔다.
 *
 * <p>{@code @Async} 대신 실행기를 직접 부른다. 커밋 뒤(AFTER_COMMIT) 리스너에서 큐가 차 거절되면
 * 그 예외가 이미 커밋된 회고 응답을 500 으로 바꾸기 때문이다. 큐가 차면 버린다 — 할 일은 DB 에
 * PENDING 으로 남아 있어 열 때 보충이 처리한다. 버린 횟수는 {@code letter.queue.rejected} 로 센다.
 * 실행기를 빈으로 등록하지 않는 것도 같은 이유다(스프링 부트 기본 실행기와 섞이지 않게).
 *
 * <p>{@code ThreadPoolTaskExecutor} 는 큐가 다 차야 코어 수를 넘겨 스레드를 늘린다. 코어 2, 최대 4 였을 때는 큐
 * 200 이 차기 전까지 늘 둘로만 돌았다. 코어와 최대를 같게 두고, 쉬는 스레드는 60초 뒤 정리한다.
 */
@Component
public class LetterTaskLauncher {

    private static final Logger log = LoggerFactory.getLogger(LetterTaskLauncher.class);

    /**
     * 함께 도는 작업 수. 작업은 거의 모든 시간을 Gemini 응답을 기다리며 보내고 DB 연결은 짧은 트랜잭션에서만 잡는다.
     * 넷이 한꺼번에 저장해도 연결 풀 10개 가운데 넷이라 요청 스레드 몫이 남는다. 더 늘리면 11월에 겪은 Gemini 429
     * (호출 한도 초과)에 먼저 닿으므로 서버 코어 수와 같은 넷에서 멈춘다.
     */
    static final int THREADS = 4;
    static final int QUEUE_CAPACITY = 200;

    private final ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
    private final Timer queueWait;
    private final Counter rejected;

    public LetterTaskLauncher(MeterRegistry meters) {
        executor.setCorePoolSize(THREADS);
        executor.setMaxPoolSize(THREADS);
        executor.setAllowCoreThreadTimeOut(true);
        executor.setQueueCapacity(QUEUE_CAPACITY);
        executor.setThreadNamePrefix("letter-");
        executor.initialize();
        // 편지 준비 시간(letter.generation)은 생성권을 얻은 뒤부터 잰다. 큐에서 기다린 시간과 밀린 개수는 따로 본다(P-15).
        queueWait = meters.timer("letter.queue.wait");
        rejected = meters.counter("letter.queue.rejected");
        Gauge.builder("letter.queue.size", executor, ThreadPoolTaskExecutor::getQueueSize).register(meters);
    }

    public void launch(Runnable task) {
        long submittedAt = System.nanoTime();
        try {
            executor.execute(() -> {
                queueWait.record(System.nanoTime() - submittedAt, TimeUnit.NANOSECONDS);
                try {
                    task.run();
                } catch (RuntimeException e) {
                    log.warn("편지 생성 작업 실패(열 때 보충이 이어받음): {}", e.getClass().getSimpleName());
                }
            });
        } catch (TaskRejectedException e) {
            rejected.increment();
            log.warn("편지 생성 큐가 가득 차 버림(열 때 보충이 이어받음)");
        }
    }

    @PreDestroy
    void shutdown() {
        executor.shutdown();
    }
}
