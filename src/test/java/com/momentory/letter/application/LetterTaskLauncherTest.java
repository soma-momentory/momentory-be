package com.momentory.letter.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class LetterTaskLauncherTest {

    private final MeterRegistry meters = new SimpleMeterRegistry();
    private final LetterTaskLauncher launcher = new LetterTaskLauncher(meters);
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void tearDown() {
        release.countDown();
        launcher.shutdown();
    }

    @Test
    void fourTasksRunAtTheSameTime() throws Exception {
        CountDownLatch running = new CountDownLatch(4);
        for (int i = 0; i < 4; i++) {
            launcher.launch(() -> {
                running.countDown();
                await(release);
            });
        }

        assertThat(running.await(2, TimeUnit.SECONDS)).as("넷이 함께 돈다").isTrue();
    }

    @Test
    void taskDroppedOnFullQueueIsCountedAndQueueIsMeasured() throws Exception {
        CountDownLatch running = new CountDownLatch(LetterTaskLauncher.THREADS);
        for (int i = 0; i < LetterTaskLauncher.THREADS; i++) {
            launcher.launch(() -> {
                running.countDown();
                await(release);
            });
        }
        assertThat(running.await(2, TimeUnit.SECONDS)).isTrue();
        for (int i = 0; i < LetterTaskLauncher.QUEUE_CAPACITY; i++) {
            launcher.launch(() -> { });
        }

        launcher.launch(() -> { });

        assertThat(meters.get("letter.queue.rejected").counter().count()).isEqualTo(1.0);
        assertThat(meters.get("letter.queue.size").gauge().value()).isEqualTo(LetterTaskLauncher.QUEUE_CAPACITY);
        release.countDown();
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).until(() ->
                meters.get("letter.queue.wait").timer().count() == LetterTaskLauncher.THREADS
                        + LetterTaskLauncher.QUEUE_CAPACITY);
        assertThat(meters.get("letter.queue.size").gauge().value()).isZero();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
