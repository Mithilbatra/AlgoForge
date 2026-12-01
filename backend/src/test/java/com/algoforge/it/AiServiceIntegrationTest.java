package com.algoforge.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.algoforge.AppProperties;
import com.algoforge.ai.AiException;
import com.algoforge.ai.AiProvider;
import com.algoforge.ai.AiService;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** AiService against the real cache/usage tables with scripted fake providers (no network). */
class AiServiceIntegrationTest extends IntegrationTest {
    static final String REVIEW = """
            {"summary": "fine", "approach": "prefix sums", "correctness_opinion": "LIKELY_CORRECT", "suspected_bugs": [],
             "time_complexity": "O(n)", "space_complexity": "O(n)", "complexity_explanation": "one pass", "fits_limits": "YES",
             "suggestions": []}""";

    /** Replies from a script: a String is returned as the model text, an AiException is thrown. */
    static final class Scripted implements AiProvider {
        final String name;
        final Deque<Object> script = new ArrayDeque<>();
        final AtomicInteger calls = new AtomicInteger();
        final List<String> prompts = new java.util.concurrent.CopyOnWriteArrayList<>();

        Scripted(String name, Object... replies) {
            this.name = name;
            script.addAll(List.of(replies));
        }

        @Override public String name() { return name; }
        @Override public boolean configured() { return true; }

        @Override
        public Completion complete(String model, String system, String user, JsonNode schema, int maxOutputTokens) throws AiException {
            calls.incrementAndGet();
            prompts.add(user);
            Object next = script.isEmpty() ? REVIEW : script.poll();
            if (next instanceof AiException e) throw e;
            return new Completion((String) next, model, 100, 50);
        }
    }

    /** Provider keys come from ai_provider_configs, so the tests do not depend on which vendors are configured. */
    String first() { return providerNames().get(0); }
    String second() { return providerNames().get(1); }
    java.util.List<String> providerNames() {
        return jdbc.sql("select provider from ai_provider_configs order by provider").query(String.class).list();
    }

    AiService service(boolean dual, int perHour, AiProvider... providers) {
        var ai = new AppProperties.Ai("k", "k", dual, 5, perHour, 30);
        return new AiService(jdbc, json, new AppProperties(null, null, null, ai, null), List.of(providers));
    }

    @Test
    void cachesIdenticalRequestsAndLogsUsage() throws Exception {
        long uid = userId(register("cache"));
        var primary = new Scripted(first(), REVIEW);
        var svc = service(false, 20, primary, new Scripted(second()));
        String prompt = "prompt " + System.nanoTime();
        assertThat(svc.review(uid, prompt)).singleElement().satisfies(c -> assertThat(c.status()).isEqualTo("OK"));
        assertThat(svc.review(uid, prompt)).singleElement().satisfies(c -> assertThat(c.status()).isEqualTo("CACHED"));
        assertThat(primary.calls.get()).isEqualTo(1);
        assertThat(jdbc.sql("select count(*) from ai_usage where user_id = ? and status = 'OK' and input_tokens = 100").param(uid)
                .query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void malformedOutputIsRejectedNotTrusted() throws Exception {
        long uid = userId(register("bad"));
        var svc = service(false, 20, new Scripted(first(), "{\"summary\": \"missing everything\"}"));
        var call = svc.review(uid, "p " + System.nanoTime()).getFirst();
        assertThat(call.status()).isEqualTo("INVALID_OUTPUT");
        assertThat(call.value()).isNull();
        var notJson = service(false, 20, new Scripted(first(), "Sure! Here is my review: looks good")).review(uid, "q " + System.nanoTime()).getFirst();
        assertThat(notJson.status()).isEqualTo("INVALID_OUTPUT");
    }

    @Test
    void aRefusingProviderFallsThroughToTheNextOne() throws Exception {
        long uid = userId(register("fallback"));
        var refusal = new AiException(AiException.Kind.FATAL, "HTTP 400: credit balance is too low");
        var broke = new Scripted(first(), refusal, refusal, refusal);
        var backup = new Scripted(second(), "{\"reply\": \"A stack keeps the open brackets.\", \"next_step\": \"Push and pop.\"}",
                REVIEW, "{\"title\": \"missing the rest\"}");
        var svc = service(false, 20, broke, backup);

        var coach = svc.coach(uid, "coach " + System.nanoTime()).orElseThrow();
        assertThat(coach.provider()).isEqualTo(second());
        assertThat(coach.value().reply()).contains("stack");
        assertThat(svc.review(uid, "review " + System.nanoTime())).singleElement()
                .satisfies(c -> assertThat(c.provider()).isEqualTo(second()))
                .satisfies(c -> assertThat(c.status()).isEqualTo("OK"));
        var twin = svc.twin(uid, "twin " + System.nanoTime()).orElseThrow();
        assertThat(twin.status()).isEqualTo("INVALID_OUTPUT");  // the second provider answered, so its result is reported
        assertThat(broke.calls.get()).isEqualTo(3);

        // When every provider fails, the error names each one's reason.
        var quota = new AiException(AiException.Kind.RETRYABLE, "HTTP 429: daily limit");
        var none = service(false, 20, new Scripted(first(), refusal), new Scripted(second(), quota, quota))
                .coach(uid, "none " + System.nanoTime()).orElseThrow();
        assertThat(none.ok()).isFalse();
        assertThat(none.error()).isEqualTo(first() + " request failed (out of credit); " + second() + " request failed (rate limit or daily quota reached)");
    }

    @Test
    void transientFailuresAreRetriedOnceThenReported() throws Exception {
        long uid = userId(register("retry"));
        var flaky = new Scripted(first(), new AiException(AiException.Kind.RETRYABLE, "HTTP 529"), REVIEW);
        assertThat(service(false, 20, flaky).review(uid, "r " + System.nanoTime()).getFirst().status()).isEqualTo("OK");
        assertThat(flaky.calls.get()).isEqualTo(2);

        var down = new Scripted(first(), new AiException(AiException.Kind.TIMEOUT, "timeout"), REVIEW);
        var call = service(false, 20, down).review(uid, "t " + System.nanoTime()).getFirst();
        assertThat(call.status()).isEqualTo("TIMEOUT");
        assertThat(down.calls.get()).isEqualTo(1);  // timeouts are not retried, so two providers fit inside the web proxy's wait

        var refused = new Scripted(first(), new AiException(AiException.Kind.FATAL, "HTTP 400"));
        assertThat(service(false, 20, refused).review(uid, "f " + System.nanoTime()).getFirst().status()).isEqualTo("ERROR");
        assertThat(refused.calls.get()).isEqualTo(1);
    }

    @Test
    void perUserHourlyLimitStopsCalls() throws Exception {
        long uid = userId(register("limit"));
        var primary = new Scripted(first());
        var svc = service(false, 2, primary);
        svc.review(uid, "a " + System.nanoTime());
        svc.review(uid, "b " + System.nanoTime());
        assertThat(svc.review(uid, "c " + System.nanoTime()).getFirst().status()).isEqualTo("RATE_LIMITED");
        assertThat(primary.calls.get()).isEqualTo(2);
    }

    @Test
    void callsStillRunningCountTowardTheHourlyLimit() throws Exception {
        long uid = userId(register("parallel"));
        var entered = new AtomicInteger();
        var release = new CountDownLatch(1);
        AiProvider slow = new AiProvider() {
            @Override public String name() { return first(); }
            @Override public boolean configured() { return true; }
            @Override public Completion complete(String model, String system, String user, JsonNode schema, int maxOutputTokens) {
                entered.incrementAndGet();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return new Completion(REVIEW, model, 100, 50);
            }
        };
        var svc = service(false, 2, slow);
        try (var pool = Executors.newFixedThreadPool(5)) {
            // Five tabs ask at once; the provider answers only once each call is either inside it or refused.
            List<Future<String>> calls = IntStream.range(0, 5)
                    .mapToObj(i -> pool.submit(() -> svc.review(uid, "tab " + i + " " + System.nanoTime()).getFirst().status())).toList();
            long end = System.nanoTime() + 10_000_000_000L;
            while (entered.get() + calls.stream().filter(Future::isDone).count() < 5 && System.nanoTime() < end) Thread.sleep(10);
            release.countDown();
            assertThat(entered.get()).isLessThanOrEqualTo(2);  // before the fix all five got through: none was logged until it ended
            for (Future<String> c : calls) assertThat(c.get()).isIn("OK", "RATE_LIMITED");
        }
        assertThat(jdbc.sql("select count(*) from ai_usage where user_id = ? and status = 'PENDING'").param(uid).query(Long.class).single()).isZero();
    }

    @Test
    void dualModeAsksBothProvidersAndSingleModeOnlyOne() throws Exception {
        long uid = userId(register("dual"));
        var c = new Scripted(first());
        var g = new Scripted(second());
        assertThat(service(true, 20, c, g).review(uid, "d " + System.nanoTime())).extracting(AiService.Call::provider)
                .containsExactlyInAnyOrder(first(), second());
        var c2 = new Scripted(first());
        var g2 = new Scripted(second());
        assertThat(service(false, 20, c2, g2).review(uid, "s " + System.nanoTime())).extracting(AiService.Call::provider).containsExactly(first());
        assertThat(g2.calls.get()).isZero();
    }
}
