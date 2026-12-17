package com.tvpirate.backend.stream;

import java.util.List;

import org.springframework.core.io.InputStreamResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.tvpirate.backend.ratelimit.RateLimitInterceptor;
import com.tvpirate.backend.ratelimit.RateLimitPolicy;
import com.tvpirate.backend.ratelimit.RateLimited;
import com.tvpirate.backend.security.AuthedUser;
import com.tvpirate.backend.stream.StreamProvider.ResolveRequest;
import com.tvpirate.backend.stream.dto.SourceDto;

import jakarta.servlet.http.HttpServletRequest;

/** The stream API: the picker list, resolve-one-provider-on-play, and the
 * token-guarded playback proxy. The proxy path is permitAll in SecurityConfig
 * — a &lt;video&gt; tag can't carry the JWT cookie, the token IS the credential.
 * vault:streaming-providers-deep-dive#architecture */
@RestController
@RequestMapping("/api/stream")
public class StreamController {

    private final StreamService streamService;
    private final StreamProxyService proxyService;

    public StreamController(StreamService streamService, StreamProxyService proxyService) {
        this.streamService = streamService;
        this.proxyService = proxyService;
    }

    /** The picker list: enabled providers only, sorted by the service. */
    @GetMapping("/providers")
    public List<String> providers() {
        return streamService.providerNames();
    }

    /**
     * Resolve through the backend failover chain and return the first working
     * provider's sources as proxied URLs — the real URL and its headers never
     * leave the server. {@code provider} is optional and only acts as a first
     * preference for older clients; the chain still falls through on failure.
     * vault:provider-failover-and-expansion-2026-12-17#failover
     */
    @GetMapping("/sources")
    @RateLimited(RateLimitPolicy.STREAM_RESOLVE)
    public List<SourceDto> sources(@RequestParam(required = false) String provider,
                                   @RequestParam String type,
                                   @RequestParam long tmdbId,
                                   @RequestParam(required = false) Integer season,
                                   @RequestParam(required = false) Integer episode,
                                   Authentication authentication,
                                   HttpServletRequest httpRequest) {
        if (!type.equals("movie") && !type.equals("tv")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "type must be movie or tv");
        }
        if (type.equals("tv") && (season == null || episode == null)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "season and episode are required for tv");
        }
        String preferred = provider == null || provider.isBlank() ? null : provider;
        if (preferred != null && !streamService.isAvailable(preferred)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "provider is not available");
        }
        StreamService.Resolved resolved;
        try {
            ResolveRequest request = new ResolveRequest(type, tmdbId, season, episode);
            if (!streamService.isCached(preferred, request)) {
                RateLimitInterceptor.chargeGlobal(httpRequest);
            }
            resolved = streamService.resolveFrom(preferred, request);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        long ownerId = ((AuthedUser) authentication.getPrincipal()).id();
        return resolved.sources().stream()
                .map(source -> new SourceDto(resolved.provider(), source.quality(), source.format(),
                        "/api/stream/proxy/" + proxyService.register(source.url(), source.headers(), ownerId)))
                .toList();
    }

    /** Streams one proxied source. The browser's Range header passes through
     * so seeking works; the CDN's 206 answers come back untouched. */
    @GetMapping("/proxy/{token}")
    public ResponseEntity<InputStreamResource> proxy(@PathVariable String token,
                                                     @RequestHeader(value = "Range", required = false) String range) {
        return proxyService.stream(token, range);
    }
}
