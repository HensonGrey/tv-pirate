package com.tvpirate.backend.stream;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Bingr's companion player Vidly. The main bingr.ac watch pages are behind a
 * Cloudflare challenge (Dec 2026), but vidly.pro still renders signed
 * multi-audio HLS master URLs straight into its HTML.
 * vault:provider-failover-and-expansion-2026-12-17#bingr
 */
@ConditionalOnProperty(name = "app.providers.bingr.enabled", havingValue = "true")
@Component
public class BingrProvider implements StreamProvider {

    private static final Logger log = LoggerFactory.getLogger(BingrProvider.class);

    private static final String VIDLY = "https://vidly.pro";
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36";
    private static final Duration PAGE_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration PLAYLIST_TIMEOUT = Duration.ofSeconds(10);
    private static final Pattern M3U8 = Pattern.compile("https?://[^\"'\\s<>\\\\]+\\.m3u8[^\"'\\s<>\\\\]*");
    private static final Pattern RESOLUTION = Pattern.compile("RESOLUTION=\\d+x(\\d+)");
    private static final int MAX_CANDIDATES = 3;
    private static final int MAX_BYTES = 1_000_000;

    private final ProviderHttp http;

    public BingrProvider(ProviderHttp http) {
        this.http = http;
    }

    @Override
    public String name() {
        return "bingr";
    }

    @Override
    public List<StreamSource> resolve(ResolveRequest request) {
        long tmdbId = request.tmdbId();
        try {
            String page = VIDLY + (request.isMovie()
                    ? "/movie/" + tmdbId
                    : "/tv/" + tmdbId + "/" + orOne(request.season()) + "/" + orOne(request.episode()));
            Map<String, String> pageHeaders = Map.of(
                    "User-Agent", USER_AGENT,
                    "Referer", VIDLY + "/",
                    "Accept", "text/html,*/*");
            ProviderHttp.Response response = http.send(new ProviderHttp.Request(
                    "GET", page, pageHeaders, null, PAGE_TIMEOUT, MAX_BYTES));
            if (!response.ok()) {
                log.warn("bingr answered with status {} for tmdb {}", response.status(), tmdbId);
                return List.of();
            }

            Set<String> urls = new LinkedHashSet<>();
            Matcher matcher = M3U8.matcher(response.text());
            while (matcher.find() && urls.size() < MAX_CANDIDATES) {
                String url = matcher.group()
                        .replace("\\u0026", "&")
                        .replace("&amp;", "&")
                        .replaceAll("\\\\+$", "");
                urls.add(url);
            }
            if (urls.isEmpty()) {
                log.warn("bingr returned no usable sources for tmdb {}", tmdbId);
                return List.of();
            }

            Map<String, String> playbackHeaders = Map.of(
                    "User-Agent", USER_AGENT,
                    "Referer", VIDLY + "/",
                    "Origin", VIDLY);
            LinkedHashMap<String, StreamSource> unique = new LinkedHashMap<>();
            for (String url : urls) {
                String playlist;
                try {
                    ProviderHttp.Response master = http.send(new ProviderHttp.Request(
                            "GET", url, playbackHeaders, null, PLAYLIST_TIMEOUT, MAX_BYTES));
                    if (!master.ok()) continue;
                    playlist = master.text();
                } catch (ProviderHttp.ProviderHttpException e) {
                    continue;
                }
                String trimmed = playlist == null ? "" : playlist.stripLeading();
                if (!trimmed.startsWith("#EXTM3U")) continue;
                String quality = qualityFromMaster(trimmed);
                unique.putIfAbsent(url + "\n" + playbackHeaders,
                        new StreamSource(quality, url, playbackHeaders, "hls"));
            }
            List<StreamSource> result = new ArrayList<>(unique.values());
            result.sort(Comparator.comparingInt(source -> StreamSourceUtils.qualityHeight(source.quality())));
            if (result.isEmpty()) log.warn("bingr returned no usable sources for tmdb {}", tmdbId);
            return result;
        } catch (ProviderHttp.ProviderHttpException e) {
            log.warn("bingr resolve failed for tmdb {} ({})", tmdbId, e.getMessage());
            return List.of();
        } catch (Exception e) {
            log.warn("bingr resolve failed for tmdb {} ({})", tmdbId, e.getClass().getSimpleName());
            return List.of();
        }
    }

    /** Use the tallest RESOLUTION advertised by the master; unknown stays "auto". */
    static String qualityFromMaster(String playlist) {
        Matcher matcher = RESOLUTION.matcher(playlist);
        int tallest = 0;
        while (matcher.find()) {
            try {
                tallest = Math.max(tallest, Integer.parseInt(matcher.group(1)));
            } catch (NumberFormatException ignored) {
                // keep looking
            }
        }
        if (tallest <= 0) return "auto";
        return tallest >= 2160 ? "2160p" : tallest + "p";
    }

    private static Integer orOne(Integer value) {
        return value == null ? 1 : value;
    }
}
