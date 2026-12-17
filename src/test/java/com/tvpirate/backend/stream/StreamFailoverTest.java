package com.tvpirate.backend.stream;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import com.tvpirate.backend.stream.StreamProvider.ResolveRequest;
import com.tvpirate.backend.stream.StreamProvider.StreamSource;

/**
 * The backend picks the provider. A miss or exception falls through to the next
 * provider; repeated failures open a per-media-type circuit that skips it for a
 * cooldown. vault:provider-failover-and-expansion-2026-12-17#failover
 */
class StreamFailoverTest {

    private static final List<StreamSource> SOURCE_A = List.of(
            new StreamSource("720p", "https://cdn.example/a/index.m3u8", Map.of(), "hls"));
    private static final List<StreamSource> SOURCE_B = List.of(
            new StreamSource("1080p", "https://cdn.example/b/index.m3u8", Map.of(), "hls"));

    @Test
    void theChainReturnsTheFirstNonEmptyProvider() {
        Scripted a = new Scripted("a", request -> SOURCE_A);
        Scripted b = new Scripted("b", request -> SOURCE_B);
        StreamService service = service("a,b", 3, 120, new AtomicLong(), a, b);

        assertThat(service.resolve(movie(550))).isEqualTo(SOURCE_A);
        assertThat(a.calls()).isEqualTo(1);
        assertThat(b.calls()).isZero();
    }

    @Test
    void anEmptyAnswerFallsThroughToTheNextProvider() {
        Scripted a = new Scripted("a", request -> List.of());
        Scripted b = new Scripted("b", request -> SOURCE_B);
        StreamService service = service("a,b", 3, 120, new AtomicLong(), a, b);

        assertThat(service.resolve(movie(550))).isEqualTo(SOURCE_B);
        assertThat(a.calls()).isEqualTo(1);
        assertThat(b.calls()).isEqualTo(1);
    }

    @Test
    void aThrowingProviderFallsThroughInsteadOfFailingTheRequest() {
        Scripted a = new Scripted("a", request -> {
            throw new IllegalStateException("upstream blew up");
        });
        Scripted b = new Scripted("b", request -> SOURCE_B);
        StreamService service = service("a,b", 3, 120, new AtomicLong(), a, b);

        assertThat(service.resolve(movie(550))).isEqualTo(SOURCE_B);
        assertThat(a.calls()).isEqualTo(1);
        assertThat(b.calls()).isEqualTo(1);
    }

    @Test
    void resolveFromNamesTheProviderThatAnswered() {
        Scripted a = new Scripted("a", request -> List.of());
        Scripted b = new Scripted("b", request -> SOURCE_B);
        StreamService service = service("a,b", 3, 120, new AtomicLong(), a, b);

        assertThat(service.resolveFrom("a", movie(550)))
                .isEqualTo(new StreamService.Resolved("b", SOURCE_B));
        assertThat(service.resolveFrom(null, movie(551)).provider()).isEqualTo("b");

        StreamService none = service("a", 3, 120, new AtomicLong(), new Scripted("a", request -> List.of()));
        assertThat(none.resolveFrom(null, movie(550)).provider()).isNull();
    }

    @Test
    void anEmptyChainReturnsAnEmptyList() {
        Scripted a = new Scripted("a", request -> List.of());
        Scripted b = new Scripted("b", request -> List.of());
        StreamService service = service("a,b", 3, 120, new AtomicLong(), a, b);

        assertThat(service.resolve(movie(550))).isEmpty();
    }

    @Test
    void anExplicitPreferredProviderGoesFirstButStillFallsThrough() {
        Scripted a = new Scripted("a", request -> SOURCE_A);
        Scripted b = new Scripted("b", request -> SOURCE_B);
        StreamService service = service("a,b", 3, 120, new AtomicLong(), a, b);

        assertThat(service.resolve("b", movie(550))).isEqualTo(SOURCE_B);
        assertThat(b.calls()).isEqualTo(1);
        assertThat(a.calls()).isZero();

        Scripted missing = new Scripted("missing", request -> List.of());
        StreamService fallback = service("missing,a", 3, 120, new AtomicLong(), missing, a);
        assertThat(fallback.resolve("missing", movie(550))).isEqualTo(SOURCE_A);
    }

    @Test
    void thePriorityListAlsoDecidesTheOrderOfProviderNames() {
        StreamService service = service("b,a", 3, 120, new AtomicLong(),
                new Scripted("a", request -> List.of()), new Scripted("b", request -> List.of()));

        assertThat(service.providerNames()).containsExactly("b", "a");
    }

    @Test
    void anUnlistedProviderIsAppendedAlphabetically() {
        StreamService service = service("b", 3, 120, new AtomicLong(),
                new Scripted("c", request -> List.of()), new Scripted("a", request -> List.of()),
                new Scripted("b", request -> List.of()));

        assertThat(service.providerNames()).containsExactly("b", "a", "c");
    }

    @Test
    void aProviderThatKeepsFailingIsSkippedAfterTheThreshold() {
        AtomicLong clock = new AtomicLong(1_000_000);
        Scripted a = new Scripted("a", request -> List.of());
        Scripted b = new Scripted("b", request -> SOURCE_B);
        StreamService service = service("a,b", 2, 120, clock, a, b);

        service.resolve(movie(1));
        service.resolve(movie(2));
        assertThat(a.calls()).isEqualTo(2);

        assertThat(service.resolve(movie(3))).isEqualTo(SOURCE_B);
        assertThat(a.calls()).isEqualTo(2); // skipped, not called again
        assertThat(b.calls()).isEqualTo(3); // b served titles 1, 2 and 3
    }

    @Test
    void afterTheCooldownTheProviderGetsAnotherTryAndRecoveryClosesItsCircuit() {
        AtomicLong clock = new AtomicLong(1_000_000);
        AtomicInteger response = new AtomicInteger(0);
        Scripted a = new Scripted("a", request -> response.get() == 0 ? List.of() : SOURCE_A);
        Scripted b = new Scripted("b", request -> SOURCE_B);
        StreamService service = service("a,b", 2, 120, clock, a, b);

        service.resolve(movie(1));
        service.resolve(movie(2));
        assertThat(a.calls()).isEqualTo(2);
        service.resolve(movie(3));
        assertThat(a.calls()).isEqualTo(2);

        clock.addAndGet(120_000);
        response.set(1);
        assertThat(service.resolve(movie(4))).isEqualTo(SOURCE_A);
        assertThat(a.calls()).isEqualTo(3);
        assertThat(service.resolve(movie(5))).isEqualTo(SOURCE_A);
        assertThat(a.calls()).isEqualTo(4);
    }

    @Test
    void circuitsArePerMediaTypeSoAMovieOnlyProviderStaysUsableForMovies() {
        AtomicLong clock = new AtomicLong(1_000_000);
        Scripted movieOnly = new Scripted("movieonly",
                request -> request.isMovie() ? SOURCE_A : List.of());
        Scripted general = new Scripted("general", request -> SOURCE_B);
        StreamService service = service("movieonly,general", 2, 120, clock, movieOnly, general);

        service.resolve(tv(1));
        service.resolve(tv(2));
        // The movie-only provider is now open for TV only: TV requests skip it.
        assertThat(service.resolve(tv(3))).isEqualTo(SOURCE_B);
        assertThat(movieOnly.calls()).isEqualTo(2);

        // ... while movies still start from it.
        assertThat(service.resolve(movie(550))).isEqualTo(SOURCE_A);
        assertThat(movieOnly.calls()).isEqualTo(3);
    }

    @Test
    void cachedEmptyAnswersDoNotCountAsNewFailures() {
        AtomicLong clock = new AtomicLong(1_000_000);
        Scripted a = new Scripted("a", request -> List.of());
        Scripted b = new Scripted("b", request -> SOURCE_B);
        StreamService service = service("a,b", 2, 120, clock, a, b);

        for (int i = 0; i < 5; i++) {
            assertThat(service.resolve(movie(550))).isEqualTo(SOURCE_B);
        }
        assertThat(a.calls()).isEqualTo(1); // negative cache, one upstream call

        service.resolve(movie(551));
        assertThat(a.calls()).isEqualTo(2); // only a fresh miss counts toward the threshold
    }

    @Test
    void whenEveryCircuitIsOpenTheChainStillTriesSoRecoveryIsNotBlocked() {
        AtomicLong clock = new AtomicLong(1_000_000);
        Scripted a = new Scripted("a", request -> List.of());
        Scripted b = new Scripted("b", request -> List.of());
        StreamService service = service("a,b", 1, 120, clock, a, b);

        service.resolve(movie(1));
        service.resolve(movie(2));
        assertThat(a.calls()).isEqualTo(2);
        assertThat(b.calls()).isEqualTo(2);

        // Both circuits are open, yet a new title still probes them instead of giving up forever.
        service.resolve(movie(3));
        assertThat(a.calls()).isEqualTo(3);
        assertThat(b.calls()).isEqualTo(3);
    }

    @Test
    void anOpenProviderIsDemotedNotDroppedSoItStillServesTitlesTheOthersLack() {
        AtomicLong clock = new AtomicLong(1_000_000);
        Scripted a = new Scripted("a", request -> request.tmdbId() == 3 ? SOURCE_A : List.of());
        Scripted b = new Scripted("b", request -> request.tmdbId() == 3 ? List.of() : SOURCE_B);
        StreamService service = service("a,b", 2, 120, clock, a, b);

        service.resolve(movie(1));
        service.resolve(movie(2)); // a is open now

        assertThat(service.resolve(movie(3))).isEqualTo(SOURCE_A); // b first, then the demoted a
        assertThat(a.calls()).isEqualTo(3);
    }

    @Test
    void aPreferredProviderIsTriedFirstEvenWhenItsCircuitIsOpen() {
        AtomicLong clock = new AtomicLong(1_000_000);
        Scripted a = new Scripted("a", request -> request.tmdbId() == 3 ? SOURCE_A : List.of());
        Scripted b = new Scripted("b", request -> SOURCE_B);
        StreamService service = service("a,b", 2, 120, clock, a, b);

        service.resolve(movie(1));
        service.resolve(movie(2)); // a is open now
        int bCalls = b.calls();

        assertThat(service.resolveFrom("a", movie(3)).provider()).isEqualTo("a");
        assertThat(b.calls()).isEqualTo(bCalls);
    }

    @Test
    void oneUpstreamFailureCountsOnceHoweverManyRequestsWaitOnIt() throws Exception {
        AtomicLong clock = new AtomicLong(1_000_000);
        CountDownLatch release = new CountDownLatch(1);
        Scripted a = new Scripted("a", request -> {
            if (request.tmdbId() == 1) {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new IllegalStateException("upstream blew up");
            }
            return SOURCE_A;
        });
        Scripted b = new Scripted("b", request -> SOURCE_B);
        StreamService service = service("a,b", 2, 120, clock, a, b);

        List<Thread> waiters = new ArrayList<>();
        for (int i = 0; i < 3; i++) waiters.add(Thread.startVirtualThread(() -> service.resolve(movie(1))));
        Thread.sleep(200); // let all three join the one in-flight call
        release.countDown();
        for (Thread waiter : waiters) waiter.join();
        assertThat(a.calls()).isEqualTo(1);

        // Threshold 2: one failure must not have opened a, so it still answers first.
        assertThat(service.resolve(movie(2))).isEqualTo(SOURCE_A);
    }

    @Test
    void aRowTheProxyWouldRefuseIsDroppedAndTheChainFallsThrough() {
        Scripted a = new Scripted("a", request -> SOURCE_A);
        Scripted b = new Scripted("b", request -> SOURCE_B);
        StreamService service = new StreamService(List.of(a, b), "a,b", 3, 120, () -> 0L,
                url -> !url.contains("/a/"));

        assertThat(service.resolveFrom(null, movie(550)))
                .isEqualTo(new StreamService.Resolved("b", SOURCE_B));
    }

    @Test
    void aChainAnswerCountsAsCachedOnlyWhenItNeedsNoUpstreamCall() {
        Scripted a = new Scripted("a", request -> List.of());
        Scripted b = new Scripted("b", request -> SOURCE_B);
        StreamService service = service("a,b", 3, 120, new AtomicLong(), a, b);

        assertThat(service.isCached(movie(550))).isFalse();
        service.resolve(movie(550));
        assertThat(service.isCached(movie(550))).isTrue();
        assertThat(service.isCached(movie(551))).isFalse();
        assertThat(a.calls()).isEqualTo(1);
        assertThat(b.calls()).isEqualTo(1);
    }

    @Test
    void aCachedEmptyChainIsStillCached() {
        Scripted a = new Scripted("a", request -> List.of());
        StreamService service = service("a", 3, 120, new AtomicLong(), a);

        assertThat(service.isCached(movie(550))).isFalse();
        service.resolve(movie(550));
        assertThat(service.isCached(movie(550))).isTrue();
        assertThat(a.calls()).isEqualTo(1);
    }

    private static StreamService service(String priority, int threshold, long cooldownSeconds,
                                         AtomicLong clock, StreamProvider... providers) {
        return new StreamService(List.of(providers), priority, threshold, cooldownSeconds, clock::get);
    }

    private static ResolveRequest movie(long tmdbId) {
        return new ResolveRequest("movie", tmdbId, null, null);
    }

    private static ResolveRequest tv(long tmdbId) {
        return new ResolveRequest("tv", tmdbId, 1, 1);
    }

    /** A provider whose answer (or exception) is scripted per request. */
    private static final class Scripted implements StreamProvider {

        private final String name;
        private final Function<ResolveRequest, List<StreamSource>> answer;
        private final AtomicInteger calls = new AtomicInteger();

        Scripted(String name, Function<ResolveRequest, List<StreamSource>> answer) {
            this.name = name;
            this.answer = answer;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public List<StreamSource> resolve(ResolveRequest request) {
            calls.incrementAndGet();
            return answer.apply(request);
        }

        int calls() {
            return calls.get();
        }
    }
}
