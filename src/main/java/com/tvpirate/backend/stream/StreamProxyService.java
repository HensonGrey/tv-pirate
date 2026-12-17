package com.tvpirate.backend.stream;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.core.io.InputStreamResource;
import org.springframework.stereotype.Component;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

/**
 * Capability-token store + streaming passthrough for provider sources. The
 * browser gets a short-lived token instead of the real URL, and every
 * request upstream replays the source's referer/origin headers — the one
 * thing a plain &lt;video&gt; tag can never do.
 * vault:streaming-providers-deep-dive#architecture
 */
@Component
public class StreamProxyService {

    private static final Logger log = LoggerFactory.getLogger(StreamProxyService.class);

    /** Tokens outlive any one play session (pauses, seeks) but not the day. */
    private static final Duration TOKEN_TTL = Duration.ofHours(6);

    private static final String BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/123.0.0.0 Safari/537.36";

    /** A tag's URI attribute: keys, init maps (videasy's fMP4 playlists carry
     * EXT-X-MAP), alternate audio/subtitle renditions, I-frame playlists. */
    private static final Pattern TAG_URI_PATTERN = Pattern.compile("URI=\"([^\"]+)\"");

    /** A redirect hop is a fresh request to a (possibly different) host — cap
     * it so a malicious or misconfigured upstream can't loop us forever. */
    private static final int MAX_REDIRECTS = 5;
    private static final Set<Integer> REDIRECT_STATUSES = Set.of(301, 302, 303, 307, 308);
    /** The registered HLS playlist type (RFC 8216 §4); Spring has no constant for it. */
    private static final MediaType HLS_PLAYLIST = MediaType.parseMediaType("application/vnd.apple.mpegurl");

    /** Root tickets only (1–6 per resolve); playlist children are sealed, never stored. */
    private final Cache<String, ProxyTarget> targets;
    private final TicketSealer sealer = new TicketSealer();
    private final ManualRedirectRequestFactory factory;
    private final PublicTargetGuard guard;

    public StreamProxyService(PublicTargetGuard guard) {
        this.guard = guard;
        // Resolves are rate limited, so roots stay far below this; W-TinyLFU
        // keeps the ones being played (read on every chunk) if it's ever hit.
        this.targets = Caffeine.newBuilder()
                .expireAfterWrite(TOKEN_TTL)
                .maximumSize(20000)
                .build();
        // Read timeout is per-read inactivity (not total) — a slow-but-alive
        // movie download must not be killed at 20 s.
        this.factory = new ManualRedirectRequestFactory();
        this.factory.setConnectTimeout(Duration.ofSeconds(5));
        this.factory.setReadTimeout(Duration.ofSeconds(20));
    }

    /** One playable source → one root ticket. The URL and its headers never
     * reach the browser; the ticket is the only handle it gets. Guarded here
     * so a source is checked before it's even mintable, not just when fetched. */
    public String register(String url, Map<String, String> headers, long ownerId) {
        guard.assertPublicTarget(url);
        String token = UUID.randomUUID().toString().replace("-", "");
        targets.put(token, new ProxyTarget(url, headers, ownerId, token));
        return token;
    }

    /** The user whose resolve minted this ticket (or its root), or null if it's unknown or expired. */
    public Long ownerOf(String token) {
        ProxyTarget target = resolve(token);
        return target == null ? null : target.ownerId();
    }

    /** A root is looked up; a sealed child is opened and takes its root's headers
     * and owner — so a child dies with its root, like any expired ticket. */
    private ProxyTarget resolve(String token) {
        if (!TicketSealer.isSealed(token)) {
            return targets.getIfPresent(token);
        }
        TicketSealer.Unsealed child = sealer.unseal(token);
        ProxyTarget root = child == null ? null : targets.getIfPresent(child.rootToken());
        return root == null ? null : new ProxyTarget(child.childUrl(), root.headers(), root.ownerId(), root.rootToken());
    }

    /** A playlist child's ticket: SSRF-checked now, like a root, and sealed instead of stored. */
    private String sealChild(String url, ProxyTarget parent) {
        guard.assertPublicTarget(url);
        return sealer.seal(parent.rootToken(), url);
    }

    /** Test hook: how many tickets the store holds. */
    long storedTicketCount() {
        targets.cleanUp();
        return targets.estimatedSize();
    }

    /** Streams a registered target back: the browser's Range header goes
     * through, and the upstream's status + range headers come back as-is so
     * the player sees real 206s. The body is streamed — never buffered.
     *
     * Provider CDNs flap under load (segments intermittently 404/502), so a
     * failed first attempt gets ONE immediate re-fetch before giving up.
     * This is proxy resilience, not provider fallback — the target is
     * always the URL the provider resolved.
     *
     * Playlists are the exception to streaming: every URI inside one is
     * rewritten to a sealed proxy ticket, so segments/
     * renditions never get fetched directly (their CDNs 403 requests
     * without the referer, which only we can replay). Playlists are small,
     * so buffering them is fine. */
    public ResponseEntity<InputStreamResource> stream(String token, String range) {
        ProxyTarget target = resolve(token);
        if (target == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                ClientHttpResponse upstream = fetchFollowingRedirects(target, range);

                if (upstream.getStatusCode().is4xxClientError()
                        || upstream.getStatusCode().is5xxServerError()) {
                    upstream.close();
                    if (attempt == 1) {
                        sleepBetweenRetries();
                        continue;
                    }
                    if (upstream.getStatusCode().value() == HttpStatus.TOO_MANY_REQUESTS.value()) {
                        // Worded like the TMDB and SubDL lines, so one New Relic alert catches every throttled upstream.
                        log.warn("video server {} answered with status 429", URI.create(target.url()).getHost());
                    }
                    return ResponseEntity.status(upstream.getStatusCode()).build();
                }

                String contentType = upstream.getHeaders().getFirst(HttpHeaders.CONTENT_TYPE);
                // Some CDNs serve playlists as text/plain or octet-stream.
                boolean isPlaylist = (contentType != null
                        && (contentType.contains("mpegurl") || contentType.contains("m3u8")))
                        || URI.create(target.url()).getPath().endsWith(".m3u8");
                if (isPlaylist) {
                    byte[] rewritten = rewritePlaylist(upstream.getBody().readAllBytes(), target);
                    return ResponseEntity.status(upstream.getStatusCode())
                            .contentType(playlistMediaType(contentType))
                            .body(new InputStreamResource(new ByteArrayInputStream(rewritten)));
                }

                HttpHeaders out = new HttpHeaders();
                copy(upstream, out, HttpHeaders.CONTENT_TYPE);
                copy(upstream, out, HttpHeaders.CONTENT_RANGE);
                copy(upstream, out, HttpHeaders.ACCEPT_RANGES);
                copy(upstream, out, HttpHeaders.CONTENT_LENGTH);
                return ResponseEntity.status(upstream.getStatusCode())
                        .headers(out)
                        .body(new InputStreamResource(upstream.getBody()));
            } catch (IOException e) {
                if (attempt == 1) {
                    sleepBetweenRetries();
                    continue;
                }
                // Unknown tokens answered above; this is an unreachable/broken CDN.
                log.warn("proxy fetch failed for token {}", token, e);
            }
        }
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).build();
    }

    /** Follows redirects ourselves — the factory below has them disabled —
     * so every hop gets the same SSRF check as the first target; blindly
     * following a 302 would let it point anywhere unchecked. */
    private ClientHttpResponse fetchFollowingRedirects(ProxyTarget target, String range) throws IOException {
        String url = target.url();
        for (int hop = 0; hop < MAX_REDIRECTS; hop++) {
            guard.assertPublicTarget(url);
            ClientHttpRequest request = factory.createRequest(URI.create(url), HttpMethod.GET);
            // MovieBox has deliberately headerless direct rows; its CDN rejects a browser UA.
            if (!target.headers().isEmpty()) {
                request.getHeaders().set(HttpHeaders.USER_AGENT, BROWSER_UA);
            }
            target.headers().forEach(request.getHeaders()::set);
            if (range != null) request.getHeaders().set(HttpHeaders.RANGE, range);
            ClientHttpResponse response = request.execute();

            String location = response.getHeaders().getFirst(HttpHeaders.LOCATION);
            if (!REDIRECT_STATUSES.contains(response.getStatusCode().value()) || location == null) {
                return response;
            }
            response.close();
            url = URI.create(url).resolve(location).toString();
        }
        throw new IOException("too many redirects: " + target.url());
    }

    /** Small pause between a failed fetch and its one retry — enough for a
     * flapping CDN edge to settle, short enough to not stall the player. */
    private static void sleepBetweenRetries() {
        try {
            Thread.sleep(300);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** A playlist recognised by its .m3u8 path can arrive with no Content-Type, or a
     * malformed one — parsing that used to 500 the whole playlist. */
    static MediaType playlistMediaType(String contentType) {
        if (contentType == null) {
            return HLS_PLAYLIST;
        }
        try {
            return MediaType.parseMediaType(contentType);
        } catch (InvalidMediaTypeException e) {
            return HLS_PLAYLIST;
        }
    }

    private static boolean isHttp(URI uri) {
        return "http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme());
    }

    /** Rewrites every URI (plain lines and any tag's URI="…") to a sealed ticket,
     * resolving relative ones against the playlist's own URL. The child
     * traces back to the parent's root and so gets its headers — the referer
     * requirement applies to init maps and segments exactly like it applies
     * to the playlist. Nothing is stored. vault:stream-proxy-deep-dive#sealed-tickets */
    byte[] rewritePlaylist(byte[] body, ProxyTarget target) throws IOException {
        URI parent = URI.create(target.url());
        List<String> rewritten = new ArrayList<>();
        for (String line : new String(body, StandardCharsets.UTF_8).split("\\r?\\n", -1)) {
            if (line.isEmpty()) {
                rewritten.add(line);
            } else if (line.startsWith("#")) {
                // Any tag's URI="…" — keys, init maps, alternate audio/subtitle and I-frame playlists.
                Matcher matcher = TAG_URI_PATTERN.matcher(line);
                URI uri = matcher.find() ? parent.resolve(matcher.group(1)) : null;
                if (uri != null && isHttp(uri)) {
                    String child = sealChild(uri.toString(), target);
                    rewritten.add(matcher.replaceFirst("URI=\"" + Matcher.quoteReplacement("/api/stream/proxy/" + child) + "\""));
                } else {
                    rewritten.add(line); // no URI, or a non-fetchable one like skd:// (DRM key ids)
                }
            } else {
                // Plain URI line — resolve relative to the playlist, then proxy it.
                String child = sealChild(parent.resolve(line.trim()).toString(), target);
                rewritten.add("/api/stream/proxy/" + child);
            }
        }
        return String.join("\n", rewritten).getBytes(StandardCharsets.UTF_8);
    }

    private static void copy(ClientHttpResponse from, HttpHeaders to, String name) {
        String value = from.getHeaders().getFirst(name);
        if (value != null) to.set(name, value);
    }

    /** Disables java.net's automatic redirect-following so every hop goes
     * through our own loop and gets the SSRF check — the default would
     * follow silently and bypass it entirely. */
    private static final class ManualRedirectRequestFactory extends SimpleClientHttpRequestFactory {
        @Override
        protected void prepareConnection(HttpURLConnection connection, String httpMethod) throws IOException {
            super.prepareConnection(connection, httpMethod);
            connection.setInstanceFollowRedirects(false);
        }
    }

    /** ownerId: the user whose resolve minted it — children inherit it, so the proxy's in-flight cap is per viewer.
     * rootToken: the stored root this target traces back to (a root's is its own). */
    record ProxyTarget(String url, Map<String, String> headers, long ownerId, String rootToken) {}
}
