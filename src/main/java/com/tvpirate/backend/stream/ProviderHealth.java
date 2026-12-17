package com.tvpirate.backend.stream;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Small circuit breaker per provider and media type. A provider that only
 * misses a few titles keeps its place in the chain; one that keeps failing is
 * skipped for a cooldown, then allowed one more try. Failures are tracked per
 * media type so a movie-only provider is not punished for TV requests.
 * vault:provider-failover-and-expansion-2026-12-17#failover
 */
final class ProviderHealth {

    private static final Logger log = LoggerFactory.getLogger(ProviderHealth.class);

    private record Key(String provider, String mediaType) {}

    private static final class State {
        int consecutiveFailures;
        long openUntilMillis;
    }

    private final int failureThreshold;
    private final long cooldownMillis;
    private final LongSupplier clockMillis;
    private final ConcurrentHashMap<Key, State> states = new ConcurrentHashMap<>();

    ProviderHealth(int failureThreshold, long cooldownSeconds, LongSupplier clockMillis) {
        this.failureThreshold = Math.max(1, failureThreshold);
        this.cooldownMillis = Math.max(0, cooldownSeconds) * 1000L;
        this.clockMillis = clockMillis;
    }

    boolean isOpen(String provider, String mediaType) {
        State state = states.get(new Key(provider, mediaType));
        if (state == null) return false;
        synchronized (state) {
            return state.openUntilMillis > clockMillis.getAsLong();
        }
    }

    void recordSuccess(String provider, String mediaType) {
        states.remove(new Key(provider, mediaType));
    }

    void recordFailure(String provider, String mediaType) {
        Key key = new Key(provider, mediaType);
        State state = states.computeIfAbsent(key, ignored -> new State());
        boolean opened = false;
        int failures;
        synchronized (state) {
            long now = clockMillis.getAsLong();
            failures = ++state.consecutiveFailures;
            if (failures >= failureThreshold) {
                // Log only the closed -> open edge, not every extra failure while open.
                opened = state.openUntilMillis <= now;
                state.openUntilMillis = now + cooldownMillis;
            }
        }
        if (opened) {
            log.warn("provider {} ({}) skipped for {}s after {} consecutive failures",
                    provider, mediaType, cooldownMillis / 1000, failures);
        }
    }
}
