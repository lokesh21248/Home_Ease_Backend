package com.homeease.backend.whatsapp;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Uses the existing private TLS Redis CI job; never sends a real WhatsApp message. */
class WhatsAppLoginRedisLiveTest {
    private static final String URL = System.getenv("REDIS_URL");
    private static final String DIGEST = "a".repeat(64);
    private static final String WRONG = "b".repeat(64);

    private void withKeys(Consumer<Fixture> test) {
        assumeTrue(URL != null && !URL.isBlank(), "Private REDIS_URL is required");
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(RedisAutoConfiguration.class))
                .withPropertyValues("spring.data.redis.url=" + URL,
                        "spring.data.redis.timeout=3000ms", "spring.data.redis.connect-timeout=5000ms")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    StringRedisTemplate t = ctx.getBean(StringRedisTemplate.class);
                    String prefix = "test:whatsapp:{" + UUID.randomUUID() + "}:";
                    var f = new Fixture(t, List.of(prefix + "cooldown", prefix + "challenge", prefix + "hour"));
                    try { test.accept(f); } finally { t.delete(f.keys); }
                });
    }

    record Fixture(StringRedisTemplate redis, List<String> keys) {
        long reserve(String id) { return redis.execute(WhatsAppLoginService.RESERVE, keys, id, "60"); }
        long commit(String id) { return redis.execute(WhatsAppLoginService.COMMIT, keys.subList(0, 2), id, DIGEST, "300"); }
        long verify(String id, String digest) {
            return redis.execute(WhatsAppLoginService.VERIFY, List.of(keys.get(1)), id, digest, "5");
        }
    }

    @Test void successfulVerificationConsumesCodeExactlyOnceEvenWithConcurrentRequests() {
        withKeys(f -> {
            assertThat(f.reserve("id")).isEqualTo(1);
            assertThat(f.commit("id")).isEqualTo(1);
            assertThat(f.redis.getExpire(f.keys.get(1))).isBetween(1L, 300L);
            assertThat(f.verify("other-id", DIGEST)).isZero();
            var a = CompletableFuture.supplyAsync(() -> f.verify("id", DIGEST));
            var b = CompletableFuture.supplyAsync(() -> f.verify("id", DIGEST));
            assertThat(List.of(a.join(), b.join())).containsExactlyInAnyOrder(0L, 1L);
        });
    }

    @Test void fifthIncorrectAttemptLocksChallenge() {
        withKeys(f -> {
            assertThat(f.reserve("id")).isEqualTo(1);
            assertThat(f.commit("id")).isEqualTo(1);
            for (int i = 0; i < 4; i++) assertThat(f.verify("id", WRONG)).isEqualTo(-1);
            assertThat(f.verify("id", WRONG)).isEqualTo(-2);
            assertThat(f.verify("id", DIGEST)).isZero();
        });
    }

    @Test void resendIsThrottledAndInvalidatesPriorChallenge() {
        withKeys(f -> {
            assertThat(f.reserve("first")).isEqualTo(1);
            assertThat(f.commit("first")).isEqualTo(1);
            assertThat(f.reserve("replacement")).isZero();
            f.redis.delete(f.keys.get(0)); // simulate cooldown having elapsed
            assertThat(f.reserve("replacement")).isEqualTo(1);
            assertThat(f.verify("first", DIGEST)).isZero();
            assertThat(f.commit("first")).isZero(); // stale provider response cannot overwrite new challenge
            assertThat(f.commit("replacement")).isEqualTo(1);
            assertThat(f.verify("replacement", DIGEST)).isEqualTo(1);
        });
    }

    @Test void anExpiredChallengeCannotBeVerified() {
        withKeys(f -> {
            assertThat(f.reserve("id")).isEqualTo(1);
            assertThat(f.commit("id")).isEqualTo(1);
            f.redis.expire(f.keys.get(1), Duration.ofMillis(1));
            awaitExpiry(f);
            assertThat(f.verify("id", DIGEST)).isZero();
        });
    }

    @Test void sixthSendWithinHourIsRejected() {
        withKeys(f -> {
            for (int i = 0; i < 5; i++) {
                assertThat(f.reserve("id-" + i)).isEqualTo(1);
                f.redis.delete(f.keys.get(0));
            }
            assertThat(f.reserve("sixth")).isZero();
        });
    }

    private static void awaitExpiry(Fixture f) {
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        while (Boolean.TRUE.equals(f.redis.hasKey(f.keys.get(1))) && System.nanoTime() < deadline) {
            try { Thread.sleep(20); } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); throw new AssertionError(e);
            }
        }
        assertThat(f.redis.hasKey(f.keys.get(1))).isFalse();
    }
}
