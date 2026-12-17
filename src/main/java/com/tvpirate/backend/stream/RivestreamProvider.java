package com.tvpirate.backend.stream;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.tvpirate.backend.tmdb.TmdbClient;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * RiveStream — the scrapper API over ten curated upstream scrapers. Rows wrap a
 * signed URL in cors.corsflix.net; we unwrap it, validate master/variant/segment
 * bytes ourselves and return only the small preferred-audio set.
 * vault:provider-replacement-plan-2026-12-17#42-rivestream--implement-second
 */
@ConditionalOnProperty(name = "app.providers.rivestream.enabled", havingValue = "true")
@Component
public class RivestreamProvider implements StreamProvider {

    private static final Logger log = LoggerFactory.getLogger(RivestreamProvider.class);

    private static final String API_BASE = "https://scrapper.rivestream.app";
    private static final String RIVE_ORIGIN = "https://www.rivestream.app";
    private static final String RIVE_REFERER = "https://www.rivestream.app/";
    private static final String DEFAULT_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    static final List<String> CURATED_PROVIDERS = List.of(
            "fortress", "electra", "ridge", "citadel", "astron",
            "armis", "kismet", "ionis", "asiacloud", "arcturus");
    private static final Set<String> HIGH_RELIABILITY = Set.of(
            "fortress", "electra", "ridge", "citadel", "astron");

    private static final int API_CONCURRENCY = 4;
    private static final int VALIDATE_CONCURRENCY = 5;
    private static final int MAX_VALIDATE_PER_LANGUAGE = 12;
    private static final Duration API_TIMEOUT = Duration.ofMillis(5500);
    private static final Duration VALIDATION_BUDGET = Duration.ofSeconds(30);
    private static final Duration API_BUDGET = Duration.ofSeconds(22);

    private static final Pattern M3U8_SUFFIX = Pattern.compile("(?i)\\.m3u8(?:$|\\?)");
    private static final Pattern MP4_SUFFIX = Pattern.compile("(?i)\\.mp4(?:$|[?#])");
    private static final Pattern PROXY_REQUIRED_HOST = Pattern.compile("(?i)minochinos\\.com");

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final ProviderHttp http;
    private final TmdbClient tmdb;

    public RivestreamProvider(ProviderHttp http, TmdbClient tmdb) {
        this.http = http;
        this.tmdb = tmdb;
    }

    @Override
    public String name() {
        return "rivestream";
    }

    @Override
    public List<StreamSource> resolve(ResolveRequest request) {
        long tmdbId = request.tmdbId();
        long start = System.nanoTime();
        try {
            String originalLanguage = resolveOriginalLanguage(request);
            List<Candidate> raw = fetchAllProviders(request, start + API_BUDGET.toNanos());

            LinkedHashMap<String, Row> unique = new LinkedHashMap<>();
            int order = 0;
            for (Candidate candidate : raw) {
                String key = firstNonBlank(
                        parseQueryParamRaw(candidate.url(), "url"),
                        parseQueryParamRaw(candidate.url(), "destination"),
                        candidate.url());
                if (key.isBlank() || unique.containsKey(key)) continue;
                ParsedQuality parsed = parseQualityAndLanguage(candidate.quality(), originalLanguage);
                unique.put(key, new Row(order++, candidate, parsed));
            }
            if (unique.isEmpty()) {
                log.warn("rivestream produced no usable sources for tmdb {} (no upstream candidates)", tmdbId);
                return List.of();
            }

            LinkedHashMap<String, List<Row>> byLanguage = new LinkedHashMap<>();
            for (Row row : unique.values()) {
                byLanguage.computeIfAbsent(row.parsed().languageCode(), k -> new ArrayList<>()).add(row);
            }
            List<String> languages = new ArrayList<>(byLanguage.keySet());
            String originalCode = languageCodeFrom(originalLanguage);
            languages.sort(Comparator.comparingInt(
                    (String code) -> languagePreference(code, originalCode)).reversed());

            long validationDeadline = start + VALIDATION_BUDGET.toNanos();
            for (String language : languages) {
                if (System.nanoTime() >= validationDeadline) break;
                List<Validated> validated = validateGroup(byLanguage.get(language), validationDeadline);
                if (!validated.isEmpty()) {
                    return toSources(validated);
                }
            }

            log.warn("rivestream produced no usable sources for tmdb {} ({} candidates after validation)",
                    tmdbId, unique.size());
            return List.of();
        } catch (ProviderHttp.ProviderHttpException e) {
            log.warn("rivestream resolve failed for tmdb {} ({})", tmdbId, e.getMessage());
            return List.of();
        } catch (Exception e) {
            log.warn("rivestream resolve failed for tmdb {} ({})", tmdbId, e.getClass().getSimpleName());
            return List.of();
        }
    }

    private String resolveOriginalLanguage(ResolveRequest request) {
        try {
            String language = request.isMovie()
                    ? tmdb.movieDetail(request.tmdbId()).originalLanguage()
                    : tmdb.tvDetail(request.tmdbId()).originalLanguage();
            return language == null || language.isBlank() ? "en" : language;
        } catch (Exception e) {
            return "en";
        }
    }

    // --- scrapper API fan-out -------------------------------------------------

    private List<Candidate> fetchAllProviders(ResolveRequest request, long apiDeadline) {
        List<Future<List<Candidate>>> futures = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(API_CONCURRENCY, runnable -> {
            Thread thread = new Thread(runnable, "rivestream-api");
            thread.setDaemon(true);
            return thread;
        });
        try {
            for (String provider : CURATED_PROVIDERS) {
                futures.add(pool.submit(() -> fetchProviderResult(provider, request, apiDeadline)));
            }
            List<Candidate> combined = new ArrayList<>();
            for (Future<List<Candidate>> future : futures) {
                long remaining = apiDeadline - System.nanoTime();
                if (remaining <= 0) {
                    future.cancel(true);
                    continue;
                }
                try {
                    List<Candidate> rows = future.get(remaining, TimeUnit.NANOSECONDS);
                    if (rows != null) combined.addAll(rows);
                } catch (TimeoutException e) {
                    future.cancel(true);
                } catch (ExecutionException | InterruptedException e) {
                    if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                }
            }
            return combined;
        } finally {
            pool.shutdownNow();
        }
    }

    private List<Candidate> fetchProviderResult(String provider, ResolveRequest request, long apiDeadline) {
        int attempts = HIGH_RELIABILITY.contains(provider) ? 2 : 1;
        String base = API_BASE + "/api/provider?provider=" + encode(provider)
                + "&id=" + encode(String.valueOf(request.tmdbId()));
        if (!request.isMovie()) {
            base += "&season=" + request.season() + "&episode=" + request.episode();
        }
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("User-Agent", DEFAULT_UA);
        headers.put("Accept", "application/json");
        headers.put("Origin", RIVE_ORIGIN);
        headers.put("Referer", RIVE_REFERER);

        for (int attempt = 0; attempt < attempts; attempt++) {
            if (System.nanoTime() >= apiDeadline) return List.of();
            try {
                ProviderHttp.Response response = http.send(new ProviderHttp.Request(
                        "GET", base, headers, null, API_TIMEOUT, 4_000_000));
                int status = response.status();
                if (status >= 400 && status < 500 && status != 429) return List.of();
                if (!response.ok()) continue;
                JsonNode root = MAPPER.readTree(response.text());
                if (root == null) continue;
                JsonNode data = root.has("data") && !root.get("data").isNull() ? root.get("data") : root;
                JsonNode sources = data == null ? null : data.get("sources");
                if (sources == null || !sources.isArray() || sources.isEmpty()) return List.of();

                List<Candidate> candidates = new ArrayList<>();
                for (JsonNode source : sources) {
                    if (source == null || !source.isObject()) continue;
                    String url = firstNonBlank(text(source, "url"), text(source, "src"),
                            text(source, "link"), text(source, "file"));
                    if (!isHttpUrl(url)) continue;
                    String quality = firstNonBlank(text(source, "quality"), text(source, "resolution"),
                            text(source, "label"), "auto");
                    String format = text(source, "format");
                    if (format.isBlank()) format = MP4_SUFFIX.matcher(url).find() ? "mp4" : "hls";
                    String lowerFormat = format.toLowerCase(Locale.ROOT);
                    if (lowerFormat.equals("dash") || lowerFormat.equals("mpd")
                            || lowerFormat.equals("mkv")) {
                        continue;
                    }
                    String lowerUrl = url.toLowerCase(Locale.ROOT);
                    if (lowerUrl.matches(".*\\.mpd(?:$|[?#]).*")
                            || lowerUrl.matches(".*\\.mkv(?:$|[?#]).*")) {
                        continue;
                    }
                    Map<String, String> rowHeaders = headersObject(source.get("headers"));
                    candidates.add(new Candidate(provider, text(source, "source"),
                            quality, format.toLowerCase(Locale.ROOT), url, rowHeaders));
                }
                return candidates;
            } catch (Exception e) {
                // A timeout/parse error is a miss for this upstream; the plugin retries only high-reliability names.
            }
        }
        return List.of();
    }

    private static Map<String, String> headersObject(JsonNode node) {
        if (node == null || !node.isObject()) return Map.of();
        LinkedHashMap<String, String> headers = new LinkedHashMap<>();
        node.properties().forEach(entry -> {
            if (entry.getValue() != null && !entry.getValue().isNull()) {
                headers.put(entry.getKey(), entry.getValue().asString(""));
            }
        });
        return headers;
    }

    // --- candidate targets and live validation -------------------------------

    private Validated validateRow(Row row) {
        Candidate candidate = row.candidate();
        CandidateTargets targets = buildCandidateTargets(candidate.url(), candidate.headers());
        if (targets == null) return null;
        boolean mp4Hint = "mp4".equalsIgnoreCase(candidate.format());
        if (probeTargetPlayable(targets.primary(), mp4Hint)) {
            String format = mp4Hint || MP4_SUFFIX.matcher(targets.primary().url()).find() ? "mp4" : "hls";
            return new Validated(row, targets.primary(), format);
        }
        if (targets.fallback() != null && probeTargetPlayable(targets.fallback(), mp4Hint)) {
            String format = mp4Hint || MP4_SUFFIX.matcher(targets.fallback().url()).find() ? "mp4" : "hls";
            return new Validated(row, targets.fallback(), format);
        }
        return null;
    }

    private List<Validated> validateGroup(List<Row> rows, long deadline) {
        List<Row> candidates = rows.subList(0, Math.min(rows.size(), MAX_VALIDATE_PER_LANGUAGE));
        ExecutorService pool = Executors.newFixedThreadPool(
                Math.min(VALIDATE_CONCURRENCY, Math.max(1, candidates.size())));
        CompletionService<Validated> completion = new ExecutorCompletionService<>(pool);
        List<Future<Validated>> futures = new ArrayList<>();
        try {
            for (Row row : candidates) {
                futures.add(completion.submit(() -> validateRow(row)));
            }
            LinkedHashMap<String, Validated> unique = new LinkedHashMap<>();
            int remaining = futures.size();
            while (remaining > 0) {
                long left = deadline - System.nanoTime();
                if (left <= 0) break;
                Future<Validated> future;
                try {
                    future = completion.poll(left, TimeUnit.NANOSECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                if (future == null) break;
                remaining--;
                try {
                    Validated validated = future.get();
                    if (validated == null) continue;
                    String key = validated.target().url() + "\n" + headerKey(validated.target().headers());
                    unique.putIfAbsent(key, validated);
                } catch (ExecutionException ignored) {
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            List<Validated> result = new ArrayList<>(unique.values());
            result.sort(Comparator
                    .comparingInt((Validated v) -> StreamSourceUtils.qualityHeight(v.row().parsed().quality()))
                    .thenComparingInt(v -> v.row().order()));
            return result;
        } finally {
            pool.shutdownNow();
        }
    }

    private List<StreamSource> toSources(List<Validated> validated) {
        List<StreamSource> sources = new ArrayList<>();
        Set<String> seenQuality = new HashSet<>();
        for (Validated value : validated) {
            if (!seenQuality.add(value.row().parsed().quality())) continue;
            sources.add(new StreamSource(
                    value.row().parsed().quality(),
                    value.target().url(),
                    value.target().headers(),
                    value.format()));
        }
        return sources;
    }

    /** Unwrap cors.corsflix.net wrappers and choose the direct target, with the cors URL as fallback. */
    static CandidateTargets buildCandidateTargets(String rawUrl, Map<String, String> explicitHeaders) {
        if (rawUrl == null || rawUrl.isBlank()) return null;
        String urlStr = rawUrl.trim();
        if (urlStr.startsWith("//")) urlStr = "https:" + urlStr;
        if (!isHttpUrl(urlStr)) return null;

        String host = extractHostname(urlStr);
        if (host.contains("corsflix.")) {
            String inner = firstNonBlank(
                    parseQueryParamRaw(urlStr, "url"),
                    parseQueryParamRaw(urlStr, "destination"));
            Map<String, String> innerHdr = parseHeadersJson(parseQueryParamRaw(urlStr, "headers"));
            Target proxy = new Target(urlStr, proxyHeaders(), true);
            if (isHttpUrl(inner)) {
                Map<String, String> directHeaders;
                if (!innerHdr.isEmpty()) {
                    directHeaders = normalizeHeaderCasing(innerHdr);
                } else {
                    directHeaders = normalizeHeaderCasing(explicitHeaders);
                }
                Target direct = new Target(inner, directHeaders, false);
                if (PROXY_REQUIRED_HOST.matcher(inner).find()) {
                    return new CandidateTargets(proxy, null);
                }
                return new CandidateTargets(direct, proxy);
            }
            return new CandidateTargets(proxy, null);
        }

        Map<String, String> mergedHeaders = explicitHeaders != null && !explicitHeaders.isEmpty()
                ? normalizeHeaderCasing(explicitHeaders)
                : normalizeHeaderCasing(Map.of());
        return new CandidateTargets(new Target(urlStr, mergedHeaders, false), null);
    }

    private static Map<String, String> proxyHeaders() {
        LinkedHashMap<String, String> headers = new LinkedHashMap<>();
        headers.put("User-Agent", DEFAULT_UA);
        headers.put("Origin", RIVE_ORIGIN);
        headers.put("Referer", RIVE_REFERER);
        return headers;
    }

    boolean probeTargetPlayable(Target target, boolean mp4Hint) {
        if (target == null || target.url() == null || target.url().isBlank()) return false;
        Map<String, String> headers = new LinkedHashMap<>(normalizeHeaderCasing(target.headers()));
        headers.put("Accept-Encoding", "identity");
        boolean isMp4 = mp4Hint || MP4_SUFFIX.matcher(target.url()).find();
        try {
            if (isMp4) {
                Map<String, String> probeHeaders = new LinkedHashMap<>(headers);
                probeHeaders.put("Range", "bytes=0-63");
                ProviderHttp.Response response = http.send(new ProviderHttp.Request(
                        "GET", target.url(), probeHeaders, null, Duration.ofMillis(4800), 64));
                if (response.status() != 206 && !response.ok()) return false;
                String contentType = nullToLower(response.header("content-type"));
                if (contentType.contains("text/html") || contentType.contains("application/json")) return false;
                byte[] bytes = response.body();
                if (bytes != null && bytes.length >= 8) {
                    if (isPng(bytes) || isHtml(bytes) || bytes[0] == 0x7b) return false;
                }
                return true;
            }

            ProviderHttp.Response master = http.send(new ProviderHttp.Request(
                    "GET", target.url(), headers, null, Duration.ofMillis(6000), 1_000_000));
            if (!master.ok()) return false;
            String masterText = master.text();
            if (masterText == null || !masterText.contains("#EXTM3U")) return false;

            String[] lines = masterText.split("\\r?\\n", -1);
            String firstChildPlaylist = "";
            String firstSegmentUrl = "";
            boolean hasKey = masterText.toLowerCase(Locale.ROOT).contains("#ext-x-key:");
            String playlistBase = master.finalUrl() == null || master.finalUrl().isBlank()
                    ? target.url() : master.finalUrl();

            for (int i = 0; i < lines.length; i++) {
                String line = lines[i].trim();
                if (line.isEmpty() || line.charAt(0) == '#') continue;
                String absolute = resolveRelativeUrl(line, playlistBase);
                String previous = i > 0 ? lines[i - 1].trim() : "";
                if (previous.startsWith("#EXT-X-STREAM-INF") || M3U8_SUFFIX.matcher(absolute).find()) {
                    firstChildPlaylist = absolute;
                } else {
                    firstSegmentUrl = absolute;
                }
                break;
            }

            if (!firstChildPlaylist.isEmpty()) {
                ProviderHttp.Response child = http.send(new ProviderHttp.Request(
                        "GET", firstChildPlaylist, headers, null, Duration.ofMillis(5200), 1_000_000));
                if (!child.ok()) return false;
                String childText = child.text();
                if (childText == null || !childText.contains("#EXTM3U")) return false;
                if (childText.toLowerCase(Locale.ROOT).contains("#ext-x-key:")) hasKey = true;
                String childBase = child.finalUrl() == null || child.finalUrl().isBlank()
                        ? firstChildPlaylist : child.finalUrl();
                for (String rawLine : childText.split("\\r?\\n", -1)) {
                    String line = rawLine.trim();
                    if (line.isEmpty() || line.charAt(0) == '#') continue;
                    firstSegmentUrl = resolveRelativeUrl(line, childBase);
                    break;
                }
            }

            if (!firstSegmentUrl.isEmpty()) {
                Map<String, String> segmentHeaders = new LinkedHashMap<>(headers);
                segmentHeaders.put("Range", "bytes=0-127");
                ProviderHttp.Response segment = http.send(new ProviderHttp.Request(
                        "GET", firstSegmentUrl, segmentHeaders, null, Duration.ofMillis(5200), 128));
                if (segment.status() != 206 && !segment.ok()) return false;
                byte[] bytes = segment.body();
                if (bytes == null || bytes.length < 8) return false;
                if (isPng(bytes)) return false;
                if (isHtml(bytes)) return false;
                if (!hasKey && bytes[0] == 0x7b) return false;
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isPng(byte[] bytes) {
        return bytes.length >= 4 && (bytes[0] & 0xff) == 0x89 && bytes[1] == 0x50
                && bytes[2] == 0x4e && bytes[3] == 0x47;
    }

    private static boolean isHtml(byte[] bytes) {
        return bytes.length >= 2 && bytes[0] == 0x3c
                && (bytes[1] == 0x21 || bytes[1] == 0x68 || bytes[1] == 0x48);
    }

    // --- pure parsing helpers -------------------------------------------------

    static String parseQueryParamRaw(String urlStr, String key) {
        if (urlStr == null) return "";
        int qIdx = urlStr.indexOf('?');
        if (qIdx < 0) return "";
        int hashIdx = urlStr.indexOf('#', qIdx);
        String query = hashIdx >= 0 ? urlStr.substring(qIdx + 1, hashIdx) : urlStr.substring(qIdx + 1);
        for (String part : query.split("&", -1)) {
            int eq = part.indexOf('=');
            String candidateKey = eq >= 0 ? part.substring(0, eq) : part;
            if (!candidateKey.equals(key)) continue;
            String value = eq >= 0 ? part.substring(eq + 1) : "";
            try {
                return URLDecoder.decode(value.replace("+", "%20"), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                return value;
            }
        }
        return "";
    }

    static String extractHostname(String urlStr) {
        if (urlStr == null) return "";
        java.util.regex.Matcher matcher = Pattern.compile("(?i)^https?://([^/?#:]+(?::\\d+)?)").matcher(urlStr);
        return matcher.find() ? matcher.group(1).toLowerCase(Locale.ROOT) : "";
    }

    static String resolveRelativeUrl(String ref, String baseUrl) {
        if (ref == null || ref.isEmpty()) return "";
        if (ref.matches("(?i)^https?://.*")) return ref;
        if (ref.startsWith("//")) return "https:" + ref;
        String base = baseUrl == null ? "" : baseUrl;
        java.util.regex.Matcher originMatcher = Pattern.compile("(?i)^(https?://[^/]+)").matcher(base);
        String origin = originMatcher.find() ? originMatcher.group(1) : "";
        if (ref.charAt(0) == '/') return origin.isEmpty() ? ref : origin + ref;
        String cleanBase = base.split("[?#]", 2)[0];
        return cleanBase.replaceFirst("/[^/]*$", "/") + ref;
    }

    static Map<String, String> normalizeHeaderCasing(Map<String, String> headers) {
        LinkedHashMap<String, String> clean = new LinkedHashMap<>();
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                String key = entry.getKey() == null ? "" : entry.getKey().trim();
                String value = entry.getValue();
                if (key.isEmpty() || value == null) continue;
                String outKey = key.equalsIgnoreCase("user-agent") ? "User-Agent" : key;
                clean.put(outKey, value);
            }
        }
        boolean hasUserAgent = clean.keySet().stream().anyMatch(k -> k.equalsIgnoreCase("user-agent"));
        if (!hasUserAgent) clean.put("User-Agent", DEFAULT_UA);
        return clean;
    }

    static Map<String, String> parseHeadersJson(String raw) {
        LinkedHashMap<String, String> headers = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) return headers;
        try {
            JsonNode node = MAPPER.readTree(raw);
            if (node == null || !node.isObject()) return headers;
            node.properties().forEach(entry -> {
                if (entry.getValue() != null && !entry.getValue().isNull()) {
                    headers.put(entry.getKey(), entry.getValue().asString(""));
                }
            });
        } catch (Exception ignored) {
        }
        return headers;
    }

    static ParsedQuality parseQualityAndLanguage(String rawQuality, String originalLanguage) {
        String qStr = rawQuality == null ? "" : rawQuality.trim();
        String languagePart = "";
        String resolutionPart = qStr;
        int pipe = qStr.indexOf('|');
        if (pipe >= 0) {
            resolutionPart = qStr.substring(0, pipe).trim();
            languagePart = qStr.substring(pipe + 1).replace('|', ' ').trim();
        }

        String quality;
        String lower = resolutionPart.toLowerCase(Locale.ROOT);
        if (lower.matches(".*\\b(4k|2160p)\\b.*")) quality = "2160p";
        else if (lower.matches(".*\\b1440p\\b.*")) quality = "1440p";
        else if (lower.matches(".*\\b1080p\\b.*")) quality = "1080p";
        else if (lower.matches(".*\\b720p\\b.*")) quality = "720p";
        else if (lower.matches(".*\\b480p\\b.*")) quality = "480p";
        else if (lower.matches(".*\\b360p\\b.*")) quality = "360p";
        else if (resolutionPart.matches("(?i)^\\d{3,4}p$")) quality = resolutionPart.toLowerCase(Locale.ROOT);
        else if (lower.matches(".*\\bhd\\b.*")) quality = "1080p";
        else if (languagePart.isEmpty() && !qStr.isEmpty() && isLanguageName(qStr)) {
            languagePart = qStr;
            quality = "auto";
        } else {
            quality = StreamSourceUtils.normalizeQuality(resolutionPart);
        }

        String languageCode = languagePart.isEmpty()
                ? languageCodeFrom(originalLanguage)
                : languageCodeFrom(languagePart);
        return new ParsedQuality(quality, languageCode);
    }

    static String languageCodeFrom(String raw) {
        if (raw == null) return "en";
        String full = raw.trim().toLowerCase(Locale.ROOT);
        if (full.isEmpty()) return "en";
        String lower = full.replaceAll("[_-]+.*$", "");
        String mapped = switch (lower) {
            case "en", "eng", "english" -> "en";
            case "hi", "hin", "hindi" -> "hi";
            case "ja", "jpn", "japanese" -> "ja";
            case "ta", "tam", "tamil" -> "ta";
            case "te", "tel", "telugu" -> "te";
            case "ml", "malayalam" -> "ml";
            case "kn", "kannada" -> "kn";
            case "ko", "kor", "korean" -> "ko";
            case "es", "spa", "spanish" -> "es";
            case "fr", "fra", "french" -> "fr";
            case "de", "ger", "german" -> "de";
            case "it", "ita", "italian" -> "it";
            case "pt", "por", "portuguese" -> "pt";
            case "ru", "rus", "russian" -> "ru";
            case "ar", "ara", "arabic" -> "ar";
            case "id", "indonesian" -> "id";
            case "zh", "chi", "chinese" -> "zh";
            case "multi" -> "multi";
            default -> full.substring(0, Math.min(2, full.length()));
        };
        return mapped;
    }

    private static boolean isLanguageName(String raw) {
        if (raw == null || raw.isBlank()) return false;
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        return Set.of("en", "eng", "english", "hi", "hin", "hindi", "ja", "jpn", "japanese",
                "ta", "tam", "tamil", "te", "tel", "telugu", "ml", "malayalam", "kn", "kannada",
                "ko", "kor", "korean", "es", "spa", "spanish", "fr", "fra", "french",
                "de", "ger", "german", "it", "ita", "italian", "pt", "por", "portuguese",
                "ru", "rus", "russian", "ar", "ara", "arabic", "id", "indonesian",
                "zh", "chi", "chinese", "multi").contains(lower);
    }

    private static int languagePreference(String code, String originalCode) {
        if (!originalCode.isEmpty() && originalCode.equals(code)) return 100;
        if ("en".equals(code)) return 90;
        return 20;
    }

    static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) return value;
        }
        return "";
    }

    private static String text(JsonNode node, String field) {
        if (node == null) return "";
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? "" : value.asString("");
    }

    private static String nullToLower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }

    private static boolean isHttpUrl(String value) {
        return value != null && value.matches("(?i)^https?://\\S+$");
    }

    private static String encode(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String headerKey(Map<String, String> headers) {
        List<String> parts = new ArrayList<>();
        headers.forEach((key, value) -> parts.add(key.toLowerCase(Locale.ROOT) + ":" + value));
        parts.sort(String::compareTo);
        return String.join("\n", parts);
    }

    // --- records --------------------------------------------------------------

    record Target(String url, Map<String, String> headers, boolean proxied) {
    }

    record CandidateTargets(Target primary, Target fallback) {
    }

    record Candidate(String provider, String sourceName, String quality, String format,
                     String url, Map<String, String> headers) {
    }

    record ParsedQuality(String quality, String languageCode) {
    }

    record Row(int order, Candidate candidate, ParsedQuality parsed) {
    }

    record Validated(Row row, Target target, String format) {
    }
}
