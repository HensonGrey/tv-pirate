package com.tvpirate.backend.stream;

import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Cinezo / Punkflix — one plain TMDB-id JSON GET returning a single HLS master.
 * vault:provider-replacement-plan-2026-12-17#41-cinezo--punkflix--implement-first
 */
@ConditionalOnProperty(name = "app.providers.cinezo.enabled", havingValue = "true")
@Component
public class CinezoProvider implements StreamProvider {

    private static final Logger log = LoggerFactory.getLogger(CinezoProvider.class);

    private static final String API_BASE = "https://punkflix.net";
    private static final String REFERER = "https://player.cinezo.live/";
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36";

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final Duration TIMEOUT = Duration.ofSeconds(8);
    private static final int MAX_BYTES = 1_000_000;

    private final ProviderHttp http;

    public CinezoProvider(ProviderHttp http) {
        this.http = http;
    }

    @Override
    public String name() {
        return "cinezo";
    }

    @Override
    public List<StreamSource> resolve(ResolveRequest request) {
        long tmdbId = request.tmdbId();
        try {
            String path = request.isMovie()
                    ? "/movie/" + tmdbId + ".json"
                    : "/tv/" + tmdbId + "/" + orOne(request.season()) + "/"
                            + orOne(request.episode()) + ".json";

            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("User-Agent", USER_AGENT);
            headers.put("Accept", "application/json");
            headers.put("Referer", REFERER);

            ProviderHttp.Response response = http.send(new ProviderHttp.Request(
                    "GET", API_BASE + path, headers, null, TIMEOUT, MAX_BYTES));
            if (!response.ok()) {
                log.warn("cinezo answered with status {} for tmdb {} from punkflix.net",
                        response.status(), tmdbId);
                return List.of();
            }

            JsonNode data = MAPPER.readTree(response.text());
            String hls = data == null ? "" : text(data.path("stream"), "hls");
            if (hls.isBlank()) {
                String original = data == null ? "" : text(data.path("stream"), "original");
                if (isHttpUrl(original) && isM3u8(original)) hls = original;
            }
            if (!isHttpUrl(hls)) {
                log.warn("cinezo returned no usable sources for tmdb {}", tmdbId);
                return List.of();
            }

            String resolution = data == null ? "" : text(data.path("quality"), "resolution");
            Map<String, String> playbackHeaders = Map.of(
                    "User-Agent", USER_AGENT,
                    "Referer", REFERER);
            return List.of(new StreamSource(
                    StreamSourceUtils.normalizeQuality(resolution), hls, playbackHeaders, "hls"));
        } catch (ProviderHttp.ProviderHttpException e) {
            log.warn("cinezo resolve failed for tmdb {} ({})", tmdbId, e.getMessage());
            return List.of();
        } catch (Exception e) {
            log.warn("cinezo resolve failed for tmdb {} ({})", tmdbId, e.getClass().getSimpleName());
            return List.of();
        }
    }

    private static Integer orOne(Integer value) {
        return value == null ? 1 : value;
    }

    private static String text(JsonNode node, String field) {
        if (node == null) return "";
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? "" : value.asString("");
    }

    private static boolean isHttpUrl(String value) {
        if (value == null || value.isBlank()) return false;
        try {
            URI uri = URI.create(value.trim());
            return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean isM3u8(String value) {
        try {
            String path = URI.create(value).getPath();
            return path != null && path.toLowerCase().endsWith(".m3u8");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
