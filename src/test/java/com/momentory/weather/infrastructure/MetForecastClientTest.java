package com.momentory.weather.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.momentory.weather.application.WeatherUpstreamException;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.core.instrument.observation.DefaultMeterObservationHandler;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntFunction;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class MetForecastClientTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void sendsRoundedCoordinatesAndCachesMinimalForecast() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            Instant now = Instant.now();
            server.enqueue(new MockResponse().addHeader("Content-Type", "application/json")
                    .setBody(json(now, "heavyrainshowersandthunder_night", "21.4", "11.2")));
            var client = new MetForecastClient(server.url("/").toString(), ObservationRegistry.NOOP);
            var first = client.forecast(37.56789, 126.97891);
            var second = client.forecast(37.56789, 126.97891);
            assertThat(first).isEqualTo(second);
            assertThat(first.condition().code()).isEqualTo("rain.heavy.showers.thunder.night");
            assertThat(first.condition().windy()).isTrue();
            assertThat(first.temperatureC()).isEqualTo(21);
            assertThat(first.updatedAt()).isEqualTo(now);
            assertThat(server.getRequestCount()).isEqualTo(1);
            var request = server.takeRequest();
            assertThat(request.getPath()).isEqualTo("/weatherapi/locationforecast/2.0/compact?lat=37.57&lon=126.98");
            assertThat(request.getHeader("User-Agent")).contains("momentory.co.kr");
        }
    }

    @Test
    void rejectsMalformedForecastAndDoesNotCacheFailure() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse().addHeader("Content-Type", "application/json").setBody("{}"));
            server.enqueue(new MockResponse().setResponseCode(500));
            var client = new MetForecastClient(server.url("/").toString(), ObservationRegistry.NOOP);
            for (int i = 0; i < 2; i++) {
                assertThatThrownBy(() -> client.forecast(37.57, 126.98))
                        .isInstanceOf(WeatherUpstreamException.class).hasMessage(null).hasNoCause();
            }
            assertThat(server.getRequestCount()).isEqualTo(2);
        }
    }

    @Test
    void allowsMissingTemperatureAndUnknownFutureSymbol() {
        Instant now = Instant.parse("2026-10-15T13:00:00Z");
        var result = MetForecastClient.parseForecast(mapper.readTree(json(now, "futureweather_day", "null", "0")), now);
        assertThat(result.temperatureC()).isNull();
        assertThat(result.condition().family()).isEqualTo("unknown");
        assertThat(result.forecastTime()).isEqualTo(now);
    }

    @Test
    void expiredProviderResponseIsNotCached() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            Instant now = Instant.now();
            for (int i = 0; i < 2; i++) {
                server.enqueue(new MockResponse().addHeader("Content-Type", "application/json")
                        .addHeader("Expires", "Wed, 21 Oct 2015 07:28:00 GMT")
                        .setBody(json(now, "clearsky_day", "20", "0")));
            }
            var client = new MetForecastClient(server.url("/").toString(), ObservationRegistry.NOOP);
            client.forecast(37.57, 126.98);
            client.forecast(37.57, 126.98);
            assertThat(server.getRequestCount()).isEqualTo(2);
        }
    }

    @Test
    void doesNotPutCoordinatesInClientMetrics() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(500));
            var meters = new SimpleMeterRegistry();
            var observations = ObservationRegistry.create();
            observations.observationConfig().observationHandler(new DefaultMeterObservationHandler(meters));
            var client = new MetForecastClient(server.url("/").toString(), observations);
            assertThatThrownBy(() -> client.forecast(37.56789, 126.97891))
                    .isInstanceOf(WeatherUpstreamException.class);
            var timer = meters.get("http.client.requests").tag("status", "500").timer();
            assertThat(timer.getId().getTag("uri")).doesNotContain("37.57", "126.98");
        }
    }

    @Test
    void classifiesFiveSecondProviderTimeout() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse().setHeadersDelay(6, TimeUnit.SECONDS)
                    .addHeader("Content-Type", "application/json")
                    .setBody(json(Instant.now(), "clearsky_day", "20", "0")));
            var client = new MetForecastClient(server.url("/").toString(), ObservationRegistry.NOOP);
            assertThatThrownBy(() -> client.forecast(37.57, 126.98))
                    .isInstanceOfSatisfying(WeatherUpstreamException.class,
                            error -> assertThat(error.reason()).isEqualTo(WeatherUpstreamException.Reason.TIMEOUT));
        }
    }

    @Test
    void backsOffAfterProviderRateLimit() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(429));
            var client = new MetForecastClient(server.url("/").toString(), ObservationRegistry.NOOP);
            for (int i = 0; i < 2; i++) {
                assertThatThrownBy(() -> client.forecast(37.57, 126.98))
                        .isInstanceOf(WeatherUpstreamException.class);
            }
            assertThat(server.getRequestCount()).isEqualTo(1);
        }
    }

    @Test
    void concurrentMissesForTheSameCellShareOneProviderCall() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            Instant now = Instant.now();
            server.setDispatcher(answering(() -> new MockResponse().setHeadersDelay(500, TimeUnit.MILLISECONDS)
                    .addHeader("Content-Type", "application/json").setBody(json(now, "clearsky_day", "20", "0"))));
            var client = new MetForecastClient(server.url("/").toString(), ObservationRegistry.NOOP);
            var results = concurrently(8, i -> client.forecast(37.57, 126.98));
            for (var result : results) assertThat(result.get(10, TimeUnit.SECONDS)).isEqualTo(results.getFirst().get());
            assertThat(server.getRequestCount()).isEqualTo(1);
        }
    }

    @Test
    void differentCellsDoNotWaitForEachOther() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            Instant now = Instant.now();
            server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    var response = new MockResponse().addHeader("Content-Type", "application/json")
                            .setBody(json(now, "clearsky_day", "20", "0"));
                    // 서울 셀은 3초 늦게, 부산 셀은 바로 답한다.
                    return request.getPath().contains("lat=37.57") ? response.setHeadersDelay(3, TimeUnit.SECONDS) : response;
                }
            });
            var client = new MetForecastClient(server.url("/").toString(), ObservationRegistry.NOOP);
            var slow = concurrently(4, i -> client.forecast(37.57, 126.98));
            Thread.sleep(200);
            long started = System.nanoTime();
            var fast = concurrently(4, i -> client.forecast(35.18, 129.08));
            for (var result : fast) result.get(10, TimeUnit.SECONDS);
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
            for (var result : slow) result.get(10, TimeUnit.SECONDS);
            assertThat(server.getRequestCount()).isEqualTo(2);
        }
    }

    @Test
    void sharedFailureIsNotCachedAndTheNextRequestRetries() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            var failing = new java.util.concurrent.atomic.AtomicBoolean(true);
            server.setDispatcher(answering(() -> failing.get()
                    ? new MockResponse().setHeadersDelay(500, TimeUnit.MILLISECONDS).setResponseCode(500)
                    : new MockResponse().addHeader("Content-Type", "application/json")
                            .setBody(json(Instant.now(), "clearsky_day", "20", "0"))));
            var client = new MetForecastClient(server.url("/").toString(), ObservationRegistry.NOOP);
            var results = concurrently(8, i -> client.forecast(37.57, 126.98));
            for (var result : results) {
                assertThatThrownBy(() -> result.get(10, TimeUnit.SECONDS)).cause()
                        .isInstanceOfSatisfying(WeatherUpstreamException.class,
                                error -> assertThat(error.reason()).isEqualTo(WeatherUpstreamException.Reason.FAILED));
            }
            assertThat(server.getRequestCount()).isEqualTo(1);
            failing.set(false);
            assertThat(client.forecast(37.57, 126.98).temperatureC()).isEqualTo(20);
            assertThat(server.getRequestCount()).isEqualTo(2);
        }
    }

    @Test
    void interruptedWaiterLeavesWithoutBlockingTheSharedCall() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse().setHeadersDelay(1, TimeUnit.SECONDS)
                    .addHeader("Content-Type", "application/json").setBody(json(Instant.now(), "clearsky_day", "20", "0")));
            var client = new MetForecastClient(server.url("/").toString(), ObservationRegistry.NOOP);
            var leader = concurrently(1, i -> client.forecast(37.57, 126.98)).getFirst();
            Thread.sleep(200);
            var failure = new AtomicReference<Throwable>();
            var interruptedAfter = new AtomicReference<Boolean>();
            Thread waiter = new Thread(() -> {
                try {
                    client.forecast(37.57, 126.98);
                } catch (RuntimeException e) {
                    failure.set(e);
                }
                interruptedAfter.set(Thread.currentThread().isInterrupted());
            });
            waiter.start();
            Thread.sleep(200);
            waiter.interrupt();
            waiter.join(500);
            assertThat(waiter.isAlive()).isFalse();
            assertThat(failure.get()).isInstanceOf(WeatherUpstreamException.class);
            assertThat(interruptedAfter.get()).isTrue();
            assertThat(leader.get(10, TimeUnit.SECONDS).temperatureC()).isEqualTo(20);
            assertThat(server.getRequestCount()).isEqualTo(1);
        }
    }

    private static Dispatcher answering(java.util.function.Supplier<MockResponse> response) {
        return new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                return response.get();
            }
        };
    }

    /** 모든 작업이 준비될 때까지 기다렸다가 한꺼번에 출발시킨다. */
    private <T> List<Future<T>> concurrently(int count, IntFunction<T> task) throws InterruptedException {
        var pool = Executors.newFixedThreadPool(count);
        var ready = new CountDownLatch(count);
        var go = new CountDownLatch(1);
        List<Future<T>> results = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int index = i;
            results.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                return task.apply(index);
            }));
        }
        ready.await();
        go.countDown();
        pool.shutdown();
        return results;
    }

    private String json(Instant time, String symbol, String temperature, String windSpeed) {
        return """
                {"properties":{"meta":{"updated_at":"%s"},"timeseries":[{"time":"%s","data":{
                  "instant":{"details":{"air_temperature":%s,"wind_speed":%s}},
                  "next_1_hours":{"summary":{"symbol_code":"%s"}}
                }}]}}
                """.formatted(time, time, temperature, windSpeed, symbol);
    }
}
