package com.tvpirate.backend.stream;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.tvpirate.backend.stream.StreamProvider.ResolveRequest;
import com.tvpirate.backend.stream.StreamProvider.StreamSource;

/**
 * Registry over the enabled StreamProviders, the resolve cache and the
 * automatic failover chain. The backend picks the provider: walk the chain in
 * priority order, return the first non-empty answer, and skip a provider whose
 * circuit is open for that media type. Caffeine's atomic get() still gives
 * single-flight per provider+title. vault:provider-failover-and-expansion-2026-12-17#failover
 */
@Service
public class StreamService {

    private static final Logger log = LoggerFactory.getLogger(StreamService.class);

    private static final Duration CACHE_TTL = Duration.ofMinutes(5);
    private static final ExecutorService RESOLVE_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();
    private static final int DEFAULT_FAILURE_THRESHOLD = 3;
    private static final long DEFAULT_COOLDOWN_SECONDS = 120;

    /** Registry key: provider + title coordinates. Season/episode are null for movies. */
    private record StreamKey(String provider, String mediaType, long tmdbId, Integer season, Integer episode) {}

    /** The provider that answered (null when none did) and its sources. */
    public record Resolved(String provider, List<StreamSource> sources) {}

    private final Map<String, StreamProvider> providers;
    private final List<String> chain;
    private final ProviderHealth health;
    private final Predicate<String> publicTarget;
    private final AsyncCache<StreamKey, List<StreamSource>> cache;

    @Autowired
    public StreamService(List<StreamProvider> providerBeans,
                         PublicTargetGuard guard,
                         @Value("${app.stream.provider-priority:}") String priority,
                         @Value("${app.stream.failure-threshold:3}") int failureThreshold,
                         @Value("${app.stream.cooldown-seconds:120}") long cooldownSeconds) {
        this(providerBeans, priority, failureThreshold, cooldownSeconds, System::currentTimeMillis,
                url -> passesGuard(guard, url));
    }

    /** Defaults for callers that do not need to tune the chain (mostly tests). */
    StreamService(List<StreamProvider> providerBeans) {
        this(providerBeans, "", DEFAULT_FAILURE_THRESHOLD, DEFAULT_COOLDOWN_SECONDS,
                System::currentTimeMillis);
    }

    /** Tests: fixture URLs (cdn.example) don't resolve, so no SSRF check here. */
    StreamService(List<StreamProvider> providerBeans, String priority, int failureThreshold,
                  long cooldownSeconds, LongSupplier clockMillis) {
        this(providerBeans, priority, failureThreshold, cooldownSeconds, clockMillis, url -> true);
    }

    StreamService(List<StreamProvider> providerBeans, String priority, int failureThreshold,
                  long cooldownSeconds, LongSupplier clockMillis, Predicate<String> publicTarget) {
        this.publicTarget = publicTarget;
        this.providers = providerBeans.stream()
                .collect(Collectors.toUnmodifiableMap(StreamProvider::name, p -> p));
        this.chain = buildChain(priority, providers);
        this.health = new ProviderHealth(failureThreshold, cooldownSeconds, clockMillis);
        this.cache = Caffeine.newBuilder()
                .expireAfterWrite(CACHE_TTL)
                .maximumSize(1000)
                .buildAsync();
    }

    /** The configured priority first, then any other enabled provider alphabetically. */
    private static List<String> buildChain(String priority, Map<String, StreamProvider> providers) {
        LinkedHashSet<String> ordered = new LinkedHashSet<>();
        if (priority != null) {
            for (String raw : priority.split(",")) {
                String name = raw.trim().toLowerCase(Locale.ROOT);
                if (!name.isEmpty() && providers.containsKey(name)) ordered.add(name);
            }
        }
        providers.keySet().stream().sorted().forEach(ordered::add);
        return List.copyOf(ordered);
    }

    /** Enabled providers in failover order. */
    public List<String> providerNames() {
        return chain;
    }

    /** Whether the provider is registered; a disabled bean never reaches the map. */
    public boolean isAvailable(String provider) {
        return providers.containsKey(provider);
    }

    /** Resolve through the failover chain, starting with the configured priority. */
    public List<StreamSource> resolve(ResolveRequest request) {
        return resolve(null, request);
    }

    /**
     * Resolve through the failover chain. A non-null {@code preferred} provider
     * is tried first (backwards compatible with the old per-provider API), then
     * the rest of the chain. Empty answers and thrown exceptions both fall
     * through to the next provider. Unknown name → IllegalArgumentException.
     */
    public List<StreamSource> resolve(String preferred, ResolveRequest request) {
        return resolveFrom(preferred, request).sources();
    }

    /** resolve(), plus which provider answered, so the player can label and switch sources. */
    public Resolved resolveFrom(String preferred, ResolveRequest request) {
        if (preferred != null) providerFor(preferred);
        for (String name : candidates(preferred, request.mediaType())) {
            List<StreamSource> sources;
            try {
                sources = cache.get(keyFor(name, request), (key, executor) -> load(name, request)).join();
            } catch (CompletionException | java.util.concurrent.CancellationException e) {
                continue; // logged and counted once, in load()
            }
            if (!sources.isEmpty()) return new Resolved(name, sources);
            log.debug("provider {} returned no sources for {} {}; trying the next provider",
                    name, request.mediaType(), request.tmdbId());
        }
        return new Resolved(null, List.of());
    }

    /**
     * One upstream call. Health is recorded here, once per call, not once per
     * request waiting on it — and a cached answer never counts again. Rows the
     * proxy would refuse are dropped here, so a blocked or unresolvable URL makes
     * the provider a miss (next provider) instead of failing the whole resolve.
     */
    private CompletableFuture<List<StreamSource>> load(String name, ResolveRequest request) {
        StreamProvider impl = providers.get(name);
        String mediaType = request.mediaType();
        return CompletableFuture.supplyAsync(() -> {
            List<StreamSource> result = impl.resolve(request);
            return result == null ? List.<StreamSource>of()
                    : result.stream().filter(source -> publicTarget.test(source.url())).toList();
        }, RESOLVE_EXECUTOR).whenComplete((sources, error) -> {
            if (error == null && !sources.isEmpty()) {
                health.recordSuccess(name, mediaType);
                return;
            }
            if (error != null) {
                Throwable cause = error.getCause() == null ? error : error.getCause();
                log.warn("provider {} failed for {} {} ({})", name, mediaType, request.tmdbId(),
                        cause.getClass().getSimpleName());
            }
            health.recordFailure(name, mediaType);
        });
    }

    /** Whether a resolve would be answered without calling any provider. */
    public boolean isCached(ResolveRequest request) {
        return isCached(null, request);
    }

    /**
     * Whether the chain starting at {@code preferred} would be answered from
     * cache without an upstream call. Cached empty answers count as cached but
     * let the walk continue to the next provider, exactly like resolve().
     */
    public boolean isCached(String preferred, ResolveRequest request) {
        if (preferred != null) providerFor(preferred);
        for (String name : candidates(preferred, request.mediaType())) {
            CompletableFuture<List<StreamSource>> future = cache.getIfPresent(keyFor(name, request));
            // In flight counts as not cached: never block here, and that call is still upstream work.
            if (future == null || !future.isDone()) return false;
            try {
                List<StreamSource> sources = future.join();
                if (sources == null) continue;
                if (!sources.isEmpty()) return true;
            } catch (CompletionException | java.util.concurrent.CancellationException e) {
                // A failed future is removed by Caffeine, so resolve() will try the provider again.
                return false;
            }
        }
        return true;
    }

    /**
     * Providers for this request, in order: the optional preferred one first
     * (the user picked it, so its health never demotes it), then the healthy
     * chain, then the open circuits. Open ones are demoted, never dropped: an
     * empty answer counts as a failure, so a run of titles one provider lacks
     * must not hide it from the titles it does have.
     */
    private List<String> candidates(String preferred, String mediaType) {
        List<String> ordered = new ArrayList<>(chain.size());
        if (preferred != null) ordered.add(preferred);
        List<String> open = new ArrayList<>();
        for (String name : chain) {
            if (name.equals(preferred)) continue;
            if (health.isOpen(name, mediaType)) open.add(name);
            else ordered.add(name);
        }
        ordered.addAll(open);
        return ordered;
    }

    private StreamProvider providerFor(String provider) {
        StreamProvider impl = providers.get(provider);
        if (impl == null) {
            throw new IllegalArgumentException("unknown provider: " + provider);
        }
        return impl;
    }

    /** The proxy's own SSRF check, as a filter: a refused row is dropped, not a 502. */
    private static boolean passesGuard(PublicTargetGuard guard, String url) {
        try {
            guard.assertPublicTarget(url);
            return true;
        } catch (ResponseStatusException e) {
            log.warn("dropped a stream row the proxy would refuse ({})", e.getReason());
            return false;
        }
    }

    private static StreamKey keyFor(String provider, ResolveRequest request) {
        return new StreamKey(provider, request.mediaType(), request.tmdbId(), request.season(), request.episode());
    }
}
