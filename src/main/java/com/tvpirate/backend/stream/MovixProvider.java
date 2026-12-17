package com.tvpirate.backend.stream;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Movix (French site, "MULTI" rows are English + French). Its purstream API
 * returns ready-to-play HLS masters keyed by TMDB id, on the fixed "cash" domain.
 * vault:provider-failover-and-expansion-2026-12-17#movix
 */
@ConditionalOnProperty(name = "app.providers.movix.enabled", havingValue = "true")
@Component
public class MovixProvider implements StreamProvider {

    private static final Logger log = LoggerFactory.getLogger(MovixProvider.class);

    // Fixed on purpose: the plugin's shared domains file (a third-party GitHub repo, 404 since
    // Dec 2026) would let whoever owns that repo redirect all movix traffic.
    private static final String DOMAIN_KEY = "cash";
    private static final String UA = "Mozilla/5.0";
    private static final String API_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final Duration API_TIMEOUT = Duration.ofSeconds(8);
    private static final Duration REDIRECT_TIMEOUT = Duration.ofSeconds(6);
    private static final int MAX_SOURCES = 6;

    private final ProviderHttp http;

    public MovixProvider(ProviderHttp http) {
        this.http = http;
    }

    @Override
    public String name() {
        return "movix";
    }

    @Override
    public List<StreamSource> resolve(ResolveRequest request) {
        long tmdbId = request.tmdbId();
        try {
            String key = DOMAIN_KEY;
            String referer = "https://movix." + key + "/";
            String path = request.isMovie()
                    ? "/api/purstream/movie/" + tmdbId + "/stream"
                    : "/api/purstream/tv/" + tmdbId + "/stream?season=" + orOne(request.season())
                            + "&episode=" + orOne(request.episode());
            ProviderHttp.Response response = http.send(new ProviderHttp.Request(
                    "GET", "https://api.movix." + key + path,
                    Map.of("Referer", referer, "User-Agent", API_UA), null, API_TIMEOUT, 500_000));
            if (!response.ok()) {
                log.warn("movix answered with status {} for tmdb {}", response.status(), tmdbId);
                return List.of();
            }
            JsonNode root = MAPPER.readTree(response.text());
            JsonNode sources = root == null ? null : root.get("sources");
            if (sources == null || !sources.isArray() || sources.isEmpty()) {
                log.warn("movix returned no usable sources for tmdb {}", tmdbId);
                return List.of();
            }

            LinkedHashMap<String, StreamSource> unique = new LinkedHashMap<>();
            int checked = 0;
            for (JsonNode source : sources) {
                if (source == null || !source.isObject() || checked >= MAX_SOURCES) continue;
                String url = text(source, "url");
                if (!isHttpUrl(url)) continue;
                checked++;
                String finalUrl = isMediaUrl(url) ? url : followRedirect(url, referer);
                if (!isHttpUrl(finalUrl)) continue;
                String quality = StreamSourceUtils.normalizeQuality(text(source, "name"));
                String format = formatOf(text(source, "format"), finalUrl);
                Map<String, String> headers = Map.of("User-Agent", UA);
                unique.putIfAbsent(finalUrl + "\n" + headers, new StreamSource(quality, finalUrl, headers, format));
            }
            List<StreamSource> result = new ArrayList<>(unique.values());
            result.sort(Comparator.comparingInt(source -> StreamSourceUtils.qualityHeight(source.quality())));
            if (result.isEmpty()) log.warn("movix returned no usable sources for tmdb {}", tmdbId);
            return result;
        } catch (ProviderHttp.ProviderHttpException e) {
            log.warn("movix resolve failed for tmdb {} ({})", tmdbId, e.getMessage());
            return List.of();
        } catch (Exception e) {
            log.warn("movix resolve failed for tmdb {} ({})", tmdbId, e.getClass().getSimpleName());
            return List.of();
        }
    }

    private String followRedirect(String url, String referer) {
        try {
            ProviderHttp.Response response = http.send(new ProviderHttp.Request(
                    "GET", url, Map.of("User-Agent", UA, "Referer", referer), null,
                    REDIRECT_TIMEOUT, 32_000));
            return isHttpUrl(response.finalUrl()) ? response.finalUrl() : "";
        } catch (ProviderHttp.ProviderHttpException e) {
            return "";
        }
    }

    private static String formatOf(String declared, String url) {
        String value = declared == null ? "" : declared.toLowerCase(Locale.ROOT);
        if (value.contains("mp4")) return "mp4";
        if (value.contains("m3u8") || value.contains("hls")) return "hls";
        return isM3u8Path(url) ? "hls" : "mp4";
    }

    private static boolean isMediaUrl(String url) {
        String path = pathOf(url).toLowerCase(Locale.ROOT);
        return path.endsWith(".m3u8") || path.endsWith(".mp4");
    }

    private static boolean isM3u8Path(String url) {
        return pathOf(url).toLowerCase(Locale.ROOT).endsWith(".m3u8");
    }

    private static String pathOf(String url) {
        try {
            String path = URI.create(url).getPath();
            return path == null ? "" : path;
        } catch (IllegalArgumentException e) {
            return "";
        }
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

    private static Integer orOne(Integer value) {
        return value == null ? 1 : value;
    }

    private static String text(JsonNode node, String field) {
        if (node == null) return "";
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? "" : value.asString("");
    }
}
