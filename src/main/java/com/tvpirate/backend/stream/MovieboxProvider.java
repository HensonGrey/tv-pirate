package com.tvpirate.backend.stream;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientResponseException;

import com.tvpirate.backend.tmdb.TmdbClient;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * MovieBox / Aoneroom — the signed Android-client API. The HMAC request signing,
 * visitor session, subject matching and H5/resource playback paths are ported
 * from the pinned reference provider; all requests still run server-side.
 * vault:provider-replacement-plan-2026-12-17#43-moviebox--implement-third-highest-effort
 */
@ConditionalOnProperty(name = "app.providers.moviebox.enabled", havingValue = "true")
@Component
public class MovieboxProvider implements StreamProvider {

    private static final Logger log = LoggerFactory.getLogger(MovieboxProvider.class);

    private static final List<String> HOST_POOL = List.of(
            "https://api.inmoviebox.com",
            "https://api4.aoneroom.com",
            "https://api3.aoneroom.com",
            "https://api6.aoneroom.com",
            "https://api5.aoneroom.com");

    private static final List<String> H5_HOST_POOL = List.of(
            "https://123moviesfree.club",
            "https://h5-api.aoneroom.com");

    private static final String BOOTSTRAP_FALLBACK_URL =
            "https://apig.inmoviebox.com/wefeed-mobile-bff/tab/ranking-list?tabId=0&categoryType=4516404531735022304&page=1&perPage=1";

    private static final String SECRET_KEY_DEFAULT_B64 = "NzZpUmwwN3MweFNOOWpxbUVXQXQ3OUVCSlp1bElRSXNWNjRGWnIyTw==";
    private static final String STOCK_CERT_SHA256 = "03d4b741632d136bc23e2de4c6adcdb7712f1980b619c183221801730bbd0410";
    private static final String BUILD_TAG_SALT = "oneroom";
    private static final String DASH_STREAM_REFERER = "https://sportslive.wine";

    private static final String PACKAGE_NAME = "com.community.oneroom";
    private static final String VERSION_NAME = "4.0.01.0813.03";
    private static final int[] VERSION_CODES = {50020117, 50020118, 50020119, 50020120, 50020121};
    private static final String[][] ANDROID_VERSIONS = {
            {"11", "RP1A.200720.011"}, {"12", "S1B.220414.015"}, {"13", "TQ2A.230405.003"}};
    private static final String[][] DEVICE_MODELS = {
            {"Redmi", "23078RKD5C"}, {"Redmi", "2201117TY"}, {"Redmi", "2201117TG"},
            {"Redmi", "22101316G"}, {"Redmi", "M2012K11AG"}};
    private static final String[] IP_PREFIXES = {
            "103.241", "49.36", "117.195", "106.198", "122.162", "157.32", "182.70", "103.58"};

    private static final Set<Integer> RETRY_STATUSES = Set.of(403, 406, 407, 429, 500, 502, 503, 504);
    private static final Duration REQUEST_TIMEOUT = Duration.ofMillis(6000);
    private static final Duration DEFAULT_BUDGET = Duration.ofSeconds(20);
    private static final long LOGIN_BACKOFF_MILLIS = 30_000;
    private static final int MAX_HOST_ATTEMPTS = 3;
    private static final int MAX_RESPONSE_BYTES = 4_000_000;

    private static final String CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36";

    private static final Pattern ADAPTIVE_URL = Pattern.compile("(?i)\\.(mpd|m3u8)(?:$|[?#])");
    private static final Pattern DIRECT_MP4_URL = Pattern.compile("(?i)\\.mp4(?:$|[?#])");
    private static final Pattern LOW_CAP = Pattern.compile("(?i)/low/(\\d{3,4})p/");

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final byte[] SECRET_KEY_BYTES = decodeSecretKey();

    private final ProviderHttp http;
    private final TmdbClient tmdb;
    private final Clock clock;
    private final Random random;
    private final Duration budget;
    private final ReentrantLock sessionLock = new ReentrantLock();
    private final AtomicInteger activeHostIndex = new AtomicInteger();
    private final AtomicInteger activeH5HostIndex = new AtomicInteger();

    private volatile SessionIdentity identity;
    private volatile String bearerToken = "";
    private volatile long h5DisabledUntil = 0L;
    private volatile long bootstrapFailedUntil = 0L;

    @Autowired
    public MovieboxProvider(ProviderHttp http, TmdbClient tmdb) {
        this(http, tmdb, Clock.systemUTC(), new Random(), DEFAULT_BUDGET);
    }

    MovieboxProvider(ProviderHttp http, TmdbClient tmdb, Clock clock, Random random) {
        this(http, tmdb, clock, random, DEFAULT_BUDGET);
    }

    MovieboxProvider(ProviderHttp http, TmdbClient tmdb, Clock clock, Random random, Duration budget) {
        this.http = http;
        this.tmdb = tmdb;
        this.clock = clock;
        this.random = random;
        this.budget = budget;
    }

    @Override
    public String name() {
        return "moviebox";
    }

    @Override
    public List<StreamSource> resolve(ResolveRequest request) {
        long tmdbId = request.tmdbId();
        long deadlineNanos = System.nanoTime() + budget.toNanos();
        try {
            boolean isMovie = request.isMovie();
            int season = isMovie ? 0 : (request.season() == null ? 1 : request.season());
            int episode = isMovie ? 0 : (request.episode() == null ? 1 : request.episode());

            Details details = fetchDetails(request);
            if (details == null || details.title().isBlank()) {
                log.warn("moviebox produced no usable sources for tmdb {}: no TMDB details", tmdbId);
                return List.of();
            }

            JsonNode best = findBestMatch(searchMovieBox(details.title(), deadlineNanos), details, isMovie);
            if (best == null && !details.originalTitle().isBlank()
                    && !details.originalTitle().equals(details.title())) {
                best = findBestMatch(searchMovieBox(details.originalTitle(), deadlineNanos), details, isMovie);
            }
            if (best == null && details.title().contains(":")) {
                String shortTitle = details.title().split(":", 2)[0].trim();
                if (!shortTitle.isEmpty()) {
                    best = findBestMatch(searchMovieBox(shortTitle, deadlineNanos), details, isMovie);
                }
            }
            if (best == null) {
                log.warn("moviebox produced no usable sources for tmdb {}: no matching subject", tmdbId);
                return List.of();
            }

            String subjectId = text(best, "subjectId");
            if (!isMovie && season > 1) {
                for (JsonNode candidate : searchMovieBox(details.title() + " Season " + season, deadlineNanos)) {
                    if (candidate == null || !candidate.isObject() || intVal(candidate, "subjectType", 0) != 2) {
                        continue;
                    }
                    String candTitle = normalizeTitle(text(candidate, "title"));
                    if (titleHasSeason(candTitle, season)) {
                        subjectId = text(candidate, "subjectId");
                        break;
                    }
                }
            }

            List<StreamSource> sources = getStreamLinks(subjectId, season, episode, details, tmdbId,
                    deadlineNanos);
            if (sources.isEmpty()) {
                log.warn("moviebox produced no usable sources for tmdb {} ({} {})",
                        tmdbId, isMovie ? "movie" : "tv",
                        isMovie ? "" : ("S" + season + "E" + episode));
                return List.of();
            }
            return sources;
        } catch (RestClientResponseException e) {
            log.warn("moviebox tmdb lookup answered with status {} for tmdb {}",
                    e.getStatusCode().value(), tmdbId);
            return List.of();
        } catch (Exception e) {
            log.warn("moviebox resolve failed for tmdb {} ({})", tmdbId, e.getClass().getSimpleName());
            return List.of();
        }
    }

    // --- TMDB metadata -------------------------------------------------------

    private Details fetchDetails(ResolveRequest request) {
        long tmdbId = request.tmdbId();
        if (request.isMovie()) {
            TmdbClient.TmdbMovieDetail detail = tmdb.movieDetail(tmdbId);
            if (detail == null) return null;
            String title = detail.title() == null ? "" : detail.title();
            String originalTitle = detail.originalTitle() == null || detail.originalTitle().isBlank()
                    ? title : detail.originalTitle();
            String language = detail.originalLanguage() == null ? "" : detail.originalLanguage();
            return new Details(title, originalTitle, yearOf(detail.releaseDate()), language,
                    "ja".equalsIgnoreCase(language) || isAnimation(detail.genres()),
                    String.valueOf(tmdbId), List.of());
        }
        TmdbClient.TmdbTvDetail detail = tmdb.tvDetail(tmdbId);
        if (detail == null) return null;
        String title = detail.name() == null ? "" : detail.name();
        String originalTitle = detail.originalName() == null || detail.originalName().isBlank()
                ? title : detail.originalName();
        String language = detail.originalLanguage() == null ? "" : detail.originalLanguage();
        List<SeasonSummary> seasons = new ArrayList<>();
        if (detail.seasons() != null) {
            for (TmdbClient.TmdbSeasonSummary season : detail.seasons()) {
                if (season == null || season.seasonNumber() == null) continue;
                seasons.add(new SeasonSummary(season.seasonNumber(),
                        season.episodeCount() == null ? 0 : season.episodeCount()));
            }
        }
        return new Details(title, originalTitle, yearOf(detail.firstAirDate()), language,
                "ja".equalsIgnoreCase(language) || isAnimation(detail.genres()),
                String.valueOf(tmdbId), seasons);
    }

    private static boolean isAnimation(List<TmdbClient.GenreEntry> genres) {
        if (genres == null) return false;
        return genres.stream().anyMatch(g -> g != null
                && (g.id() == 16 || (g.name() != null && "animation".equalsIgnoreCase(g.name()))));
    }

    private static String yearOf(String date) {
        if (date == null || date.length() < 4) return "";
        return date.substring(0, 4);
    }

    // --- signed mobile API ---------------------------------------------------

    private static byte[] decodeSecretKey() {
        String first = new String(Base64.getDecoder().decode(SECRET_KEY_DEFAULT_B64), StandardCharsets.UTF_8);
        return Base64.getDecoder().decode(first.trim());
    }

    static String md5Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("MD5").digest(bytes);
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte value : digest) hex.append(String.format("%02x", value & 0xff));
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException("MD5 unavailable");
        }
    }

    private static byte[] md5Bytes(byte[] bytes) {
        try {
            return MessageDigest.getInstance("MD5").digest(bytes);
        } catch (Exception e) {
            throw new IllegalStateException("MD5 unavailable");
        }
    }

    private static String hmacMd5Base64(String canonical) {
        try {
            Mac mac = Mac.getInstance("HmacMD5");
            mac.init(new SecretKeySpec(SECRET_KEY_BYTES, "HmacMD5"));
            return Base64.getEncoder().encodeToString(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("HmacMD5 unavailable");
        }
    }

    static String clientToken(long ts) {
        String timestamp = String.valueOf(ts);
        String reversed = new StringBuilder(timestamp).reverse().toString();
        return timestamp + "," + md5Hex(reversed.getBytes(StandardCharsets.UTF_8));
    }

    static String clientBuild(long ts, int rand) {
        long seconds = ts / 1000;
        String millis = String.format("%03d", ts % 1000);
        String stamp = seconds + millis + "000" + rand;
        String hash = md5Hex((STOCK_CERT_SHA256 + BUILD_TAG_SALT + stamp).getBytes(StandardCharsets.UTF_8));
        return stamp + "." + hash;
    }

    private static String decodeQueryComponentSafe(String value) {
        if (value == null) return "";
        try {
            return java.net.URLDecoder.decode(value.replace("+", "%20"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return value;
        }
    }

    static String canonicalPath(String url) {
        String clean = url == null ? "" : url.split("#", 2)[0];
        String noProto = clean.replaceFirst("(?i)^https?://[^/]+", "");
        if (noProto.isEmpty() || noProto.charAt(0) == '?') noProto = "/" + noProto;
        int queryIndex = noProto.indexOf('?');
        String path = queryIndex < 0 ? noProto : noProto.substring(0, queryIndex);
        String query = queryIndex < 0 ? "" : noProto.substring(queryIndex + 1);
        if (!query.isEmpty()) {
            List<String[]> pairs = new ArrayList<>();
            for (String segment : query.split("&", -1)) {
                if (segment.isEmpty()) continue;
                int eq = segment.indexOf('=');
                String name = decodeQueryComponentSafe(eq < 0 ? segment : segment.substring(0, eq));
                String value = eq < 0 ? "" : decodeQueryComponentSafe(segment.substring(eq + 1));
                pairs.add(new String[] {name, value});
            }
            pairs.sort(Comparator.comparing(pair -> pair[0]));
            StringBuilder rebuilt = new StringBuilder();
            for (String[] pair : pairs) {
                if (rebuilt.length() > 0) rebuilt.append('&');
                rebuilt.append(pair[0]).append('=').append(pair[1]);
            }
            query = rebuilt.toString();
        }
        return query.isEmpty() ? path : path + "?" + query;
    }

    static String trSignature(String method, String accept, String contentType, String url,
                              String body, long ts) {
        String bodyLength = "";
        String bodyHash = "";
        if (body != null && !body.isEmpty()) {
            byte[] allBytes = body.getBytes(StandardCharsets.UTF_8);
            bodyLength = String.valueOf(allBytes.length);
            byte[] slice = allBytes.length > 102400 ? Arrays.copyOf(allBytes, 102400) : allBytes;
            bodyHash = md5Hex(slice);
        }
        String canonical = String.join("\n",
                method.toUpperCase(Locale.ROOT),
                accept == null ? "" : accept,
                contentType == null ? "" : contentType,
                bodyLength,
                String.valueOf(ts),
                bodyHash,
                canonicalPath(url));
        return ts + "|2|" + hmacMd5Base64(canonical);
    }

    private SessionIdentity identity() {
        SessionIdentity current = identity;
        if (current != null) return current;
        sessionLock.lock();
        try {
            if (identity != null) return identity;
            String[] android = ANDROID_VERSIONS[random.nextInt(ANDROID_VERSIONS.length)];
            String[] device = DEVICE_MODELS[random.nextInt(DEVICE_MODELS.length)];
            int versionCode = VERSION_CODES[random.nextInt(VERSION_CODES.length)];
            String gaid = randomHex(8) + "-" + randomHex(4) + "-" + randomHex(4) + "-"
                    + randomHex(4) + "-" + randomHex(12);
            String ipPrefix = IP_PREFIXES[random.nextInt(IP_PREFIXES.length)];
            String spoofedIp = ipPrefix + "." + (random.nextInt(250) + 1) + "." + (random.nextInt(250) + 1);
            String userAgent = PACKAGE_NAME + "/" + versionCode
                    + " (Linux; U; Android " + android[0] + "; en_US; " + device[1]
                    + "; Build/" + android[1] + "; Cronet/135.0.7012.3)";
            identity = new SessionIdentity(randomHex(32), gaid, device[0], device[1], android[0],
                    android[1], versionCode, spoofedIp, userAgent);
            return identity;
        } finally {
            sessionLock.unlock();
        }
    }

    private String randomHex(int length) {
        String chars = "0123456789abcdef";
        StringBuilder out = new StringBuilder(length);
        for (int i = 0; i < length; i++) out.append(chars.charAt(random.nextInt(16)));
        return out.toString();
    }

    private String clientInfoJson(SessionIdentity id, String buildTag) {
        try {
            LinkedHashMap<String, Object> info = new LinkedHashMap<>();
            info.put("package_name", PACKAGE_NAME);
            info.put("version_name", VERSION_NAME);
            info.put("version_code", id.versionCode());
            info.put("os", "android");
            info.put("os_version", id.osVersion());
            info.put("install_ch", "ps");
            info.put("device_id", id.deviceId());
            info.put("install_store", "ps");
            info.put("gaid", id.gaid());
            info.put("brand", id.brand());
            info.put("model", id.model());
            info.put("system_language", "en");
            info.put("net", "NETWORK_WIFI");
            info.put("region", "US");
            info.put("timezone", "Asia/Kolkata");
            info.put("sp_code", "40401");
            info.put("X-Play-Mode", "2");
            info.put("X-Client-Build", buildTag);
            return MAPPER.writeValueAsString(info);
        } catch (Exception e) {
            throw new IllegalStateException("could not build client info");
        }
    }

    private Map<String, String> buildSignedHeaders(String method, String url, String body,
                                                   Map<String, String> customHeaders, boolean includeAuth) {
        SessionIdentity id = identity();
        long ts = clock.millis();
        Map<String, String> headersIn = customHeaders == null ? Map.of() : customHeaders;
        String accept = headersIn.getOrDefault("Accept", "application/json");
        String contentType = headersIn.getOrDefault("Content-Type",
                body != null ? "application/json; charset=utf-8" : "application/json");
        String buildTag = clientBuild(ts, random.nextInt(1000));
        String clientInfo = clientInfoJson(id, buildTag);

        LinkedHashMap<String, String> headers = new LinkedHashMap<>();
        headers.put("User-Agent", id.userAgent());
        headers.put("Accept", accept);
        headers.put("Content-Type", contentType);
        headers.put("x-client-token", clientToken(ts));
        headers.put("x-tr-signature", trSignature(method, accept, contentType, url, body, ts));
        headers.put("x-client-build", buildTag);
        headers.put("x-client-info", clientInfo);
        headers.put("x-client-status", "0");
        headers.put("x-forwarded-for", id.spoofedIp());
        headers.putAll(headersIn);
        if (includeAuth && bearerToken != null && !bearerToken.isBlank()) {
            headers.put("Authorization", "Bearer " + bearerToken);
        }
        return headers;
    }

    private static String xUserToken(ProviderHttp.Response response) {
        String xUser = response.header("x-user");
        if (xUser == null || xUser.isBlank()) return "";
        try {
            JsonNode parsed = MAPPER.readTree(xUser);
            return parsed == null ? "" : text(parsed, "token");
        } catch (Exception e) {
            return "";
        }
    }

    private record RawResponse(boolean ok, int status, JsonNode data, boolean authError) {
    }

    private RawResponse sendRawSigned(String method, String pathOrUrl, String body,
                                      Map<String, String> customHeaders, boolean includeAuth,
                                      long deadlineNanos) {
        boolean isFullUrl = pathOrUrl.matches("(?i)^https?://.*");
        String host = isFullUrl ? RivestreamProvider.extractHostname(pathOrUrl) : "";
        boolean hostInPool = HOST_POOL.stream().anyMatch(poolHost -> poolHost.contains(host));
        List<String> targets = new ArrayList<>();
        if (isFullUrl && !hostInPool) {
            targets.add(pathOrUrl);
        } else {
            String relativePath = isFullUrl
                    ? pathOrUrl.replaceFirst("(?i)^https?://[^/]+", "") : pathOrUrl;
            int start = activeHostIndex.get();
            int hostCount = Math.min(MAX_HOST_ATTEMPTS, HOST_POOL.size());
            for (int i = 0; i < hostCount; i++) {
                int index = Math.floorMod(start + i, HOST_POOL.size());
                targets.add(HOST_POOL.get(index) + relativePath);
            }
        }

        int start = activeHostIndex.get();
        boolean sawForbidden = false;
        for (int attempt = 0; attempt < targets.size(); attempt++) {
            long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0) break;
            String targetUrl = targets.get(attempt);
            int hostOffset = Math.floorMod(start + attempt, HOST_POOL.size());
            Map<String, String> headers;
            try {
                headers = buildSignedHeaders(method, targetUrl, body, customHeaders, includeAuth);
            } catch (Exception e) {
                continue;
            }
            ProviderHttp.Response response;
            try {
                Duration timeout = Duration.ofNanos(Math.min(REQUEST_TIMEOUT.toNanos(), remaining));
                response = http.send(new ProviderHttp.Request(method, targetUrl, headers, body,
                        timeout, MAX_RESPONSE_BYTES));
            } catch (Exception e) {
                continue;
            }

            String xUserToken = xUserToken(response);
            if (!xUserToken.isBlank()) bearerToken = xUserToken;

            int status = response.status();
            if (status == 401) return new RawResponse(false, 401, null, true);
            if (status == 403) {
                sawForbidden = true;
                continue;
            }
            if (RETRY_STATUSES.contains(status)) continue;
            if (!response.ok()) return new RawResponse(false, status, null, sawForbidden);

            JsonNode parsed = parseJson(response.text());
            if (targets.size() > 1) activeHostIndex.set(hostOffset);
            if (parsed != null && parsed.isObject() && parsed.has("code")
                    && parsed.get("code").isNumber() && parsed.get("code").asInt() != 0) {
                if (isAuthMessage(text(parsed, "message"))) {
                    return new RawResponse(false, status, parsed, true);
                }
                continue;
            }
            return new RawResponse(true, status, parsed, false);
        }
        return new RawResponse(false, 0, null, sawForbidden);
    }

    private static boolean isAuthMessage(String message) {
        String lower = message == null ? "" : message.toLowerCase(Locale.ROOT);
        return lower.contains("token") || lower.contains("auth") || lower.contains("login");
    }

    private boolean isTokenValid(String token) {
        if (token == null || token.isBlank()) return false;
        try {
            String[] parts = token.split("\\.");
            if (parts.length < 2) return true;
            byte[] payload = decodeBase64Lenient(parts[1]);
            JsonNode node = MAPPER.readTree(new String(payload, StandardCharsets.UTF_8));
            long exp = node == null ? 0 : node.path("exp").asLong(0);
            if (exp == 0) return true;
            return exp > clock.millis() / 1000 + 3600;
        } catch (Exception e) {
            return true;
        }
    }

    private String sessionToken(long deadlineNanos) {
        if (isTokenValid(bearerToken)) return bearerToken;
        sessionLock.lock();
        try {
            if (isTokenValid(bearerToken)) return bearerToken;
            if (clock.millis() < bootstrapFailedUntil) return "";
            bootstrapLocked(deadlineNanos);
            return bearerToken;
        } finally {
            sessionLock.unlock();
        }
    }

    private String refreshSession(String failedToken, long deadlineNanos) {
        sessionLock.lock();
        try {
            if (bearerToken != null && !bearerToken.isBlank() && !bearerToken.equals(failedToken)
                    && isTokenValid(bearerToken)) {
                return bearerToken;
            }
            if (clock.millis() < bootstrapFailedUntil) return "";
            bearerToken = "";
            bootstrapLocked(deadlineNanos);
            return bearerToken;
        } finally {
            sessionLock.unlock();
        }
    }

    private void bootstrapLocked(long deadlineNanos) {
        if (System.nanoTime() >= deadlineNanos) return;
        RawResponse login = sendRawSigned("POST", "/wefeed-mobile-bff/user-api/visitor-login",
                "{}", null, false, deadlineNanos);
        if (login.ok && login.data != null) {
            String token = text(login.data.path("data"), "token");
            if (!token.isBlank()) {
                bearerToken = token;
                bootstrapFailedUntil = 0;
                return;
            }
        }
        if (!bearerToken.isBlank()) {
            bootstrapFailedUntil = 0;
            return;
        }
        if (System.nanoTime() < deadlineNanos) {
            sendRawSigned("GET", "/wefeed-mobile-bff/tab-operating?page=1&tabId=0&version=",
                    null, null, false, deadlineNanos);
        }
        if (!bearerToken.isBlank()) {
            bootstrapFailedUntil = 0;
            return;
        }
        if (System.nanoTime() < deadlineNanos) {
            sendRawSigned("GET", BOOTSTRAP_FALLBACK_URL, null, null, false, deadlineNanos);
        }
        if (!bearerToken.isBlank()) {
            bootstrapFailedUntil = 0;
        } else {
            bootstrapFailedUntil = clock.millis() + LOGIN_BACKOFF_MILLIS;
        }
    }

    private JsonNode movieBoxRequest(String method, String path, String body, long deadlineNanos) {
        if (System.nanoTime() >= deadlineNanos) return null;
        String usedToken = sessionToken(deadlineNanos);
        if (usedToken.isBlank() || System.nanoTime() >= deadlineNanos) return null;
        RawResponse response = sendRawSigned(method, path, body, null, true, deadlineNanos);
        if (!response.ok && response.authError && System.nanoTime() < deadlineNanos) {
            String fresh = refreshSession(usedToken, deadlineNanos);
            if (!fresh.isBlank() && System.nanoTime() < deadlineNanos) {
                response = sendRawSigned(method, path, body, null, true, deadlineNanos);
            }
        }
        return response.ok ? response.data : null;
    }

    private static JsonNode parseJson(String text) {
        if (text == null || text.isBlank()) return null;
        try {
            return MAPPER.readTree(text);
        } catch (Exception e) {
            return null;
        }
    }

    // --- search and matching -------------------------------------------------

    private List<JsonNode> searchMovieBox(String query, long deadlineNanos) {
        try {
            if (System.nanoTime() >= deadlineNanos) return List.of();
            LinkedHashMap<String, Object> payload = new LinkedHashMap<>();
            payload.put("keyword", query);
            payload.put("page", 1);
            payload.put("perPage", 20);
            payload.put("subjectType", 0);
            JsonNode response = movieBoxRequest("POST", "/wefeed-mobile-bff/subject-api/search",
                    MAPPER.writeValueAsString(payload), deadlineNanos);
            JsonNode data = response == null ? null : response.get("data");
            JsonNode items = data == null ? null : data.get("items");
            if (items == null || !items.isArray()) items = data == null ? null : data.get("list");
            if (items != null && items.isArray() && !items.isEmpty()) return toList(items);
            if (System.nanoTime() >= deadlineNanos) return List.of();

            LinkedHashMap<String, Object> payloadV2 = new LinkedHashMap<>();
            payloadV2.put("page", 1);
            payloadV2.put("perPage", 20);
            payloadV2.put("keyword", query);
            payloadV2.put("restrictKid", 0);
            JsonNode responseV2 = movieBoxRequest("POST", "/wefeed-mobile-bff/subject-api/search/v2",
                    MAPPER.writeValueAsString(payloadV2), deadlineNanos);
            JsonNode results = responseV2 == null ? null : responseV2.path("data").get("results");
            List<JsonNode> all = new ArrayList<>();
            if (results != null && results.isArray()) {
                for (JsonNode group : results) {
                    JsonNode subjects = group == null ? null : group.get("subjects");
                    if (subjects != null && subjects.isArray()) all.addAll(toList(subjects));
                }
            }
            return all;
        } catch (Exception e) {
            return List.of();
        }
    }

    private static List<JsonNode> toList(JsonNode array) {
        List<JsonNode> list = new ArrayList<>();
        if (array != null && array.isArray()) {
            for (JsonNode item : array) list.add(item);
        }
        return list;
    }

    static String normalizeTitle(String input) {
        if (input == null) return "";
        String value = input
                .replaceAll("\\[[^\\]]*\\]", " ")
                .replaceAll("\\([^)]*\\)", " ")
                .replaceAll("(?i)\\bS\\d+(?:-S\\d+)?\\b", " ")
                .replaceAll("(?i)\\b(dub|dubbed|sub|subbed|hd|4k|hindi|tamil|telugu|malayalam|kannada|english|dual audio|netflix)\\b", " ")
                .toLowerCase(Locale.ROOT)
                .replace(":", " ")
                .replaceAll("[^a-z0-9\\s]", " ")
                .replaceAll("\\s+", " ")
                .trim();
        return value;
    }

    static boolean titleHasSeason(String normalizedTitle, int season) {
        return Pattern.compile("\\bseason " + season + "\\b").matcher(normalizedTitle).find();
    }

    static JsonNode findBestMatch(List<JsonNode> subjects, Details details, boolean isMovie) {
        if (subjects == null || subjects.isEmpty()) return null;
        String target = normalizeTitle(details.title());
        String original = details.originalTitle() == null ? "" : normalizeTitle(details.originalTitle());
        int targetType = isMovie ? 1 : 2;
        int targetYear = parseIntOrZero(details.year());
        JsonNode best = null;
        int bestScore = 0;

        for (JsonNode subject : subjects) {
            if (subject == null || !subject.isObject()) continue;
            if (intVal(subject, "subjectType", 0) != targetType) continue;
            String rawTitle = text(subject, "title");
            String candidate = normalizeTitle(rawTitle);
            if (candidate.isEmpty()) continue;

            int score = 0;
            if (candidate.equals(target) || (!original.isEmpty() && candidate.equals(original))) {
                score += 60;
            } else if (candidate.contains(target) || target.contains(candidate)
                    || (!original.isEmpty() && (candidate.contains(original) || original.contains(candidate)))) {
                score += 25;
            } else {
                continue;
            }

            String candidateYearText = text(subject, "year");
            if (candidateYearText.isBlank()) {
                String releaseDate = text(subject, "releaseDate");
                candidateYearText = releaseDate.length() >= 4 ? releaseDate.substring(0, 4) : "";
            }
            int candidateYear = parseIntOrZero(candidateYearText);
            if (targetYear != 0 && candidateYear != 0) {
                int difference = Math.abs(targetYear - candidateYear);
                if (difference == 0) score += 40;
                else if (difference == 1) score += 25;
                else if (difference >= 3) score -= 50;
            }

            String genre = text(subject, "genre").toLowerCase(Locale.ROOT);
            String titleLower = rawTitle.toLowerCase(Locale.ROOT);
            boolean candidateAnime = genre.contains("anime") || genre.contains("animation");
            boolean candidateNetflixLive = titleLower.contains("[netflix]")
                    || titleLower.contains("live action") || titleLower.contains("live-action");
            if (details.isAnime()) {
                if (candidateAnime) score += 50;
                if (candidateNetflixLive) score -= 60;
            } else {
                if (candidateAnime) score -= 60;
                if (candidateNetflixLive) score += 20;
            }

            JsonNode hasResource = subject.get("hasResource");
            if (hasResource != null && hasResource.isBoolean()) {
                if (!hasResource.asBoolean()) score -= 25;
                else score += 15;
            }
            if (!rawTitle.matches(".*\\[[^\\]]+\\].*")) score += 3;

            if (score > bestScore) {
                bestScore = score;
                best = subject;
            }
        }
        return bestScore >= 45 ? best : null;
    }

    // --- dubs, episodes and playback -----------------------------------------

    private List<Dub> prioritizeDubs(JsonNode subjectData, String subjectId, Details details) {
        List<Dub> dubs = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        JsonNode dubsNode = subjectData.get("dubs");
        if (dubsNode != null && dubsNode.isArray()) {
            for (JsonNode dubNode : dubsNode) {
                if (dubNode == null || !dubNode.isObject()) continue;
                String id = text(dubNode, "subjectId");
                if (id.isEmpty() || !seen.add(id)) continue;
                String lang = text(dubNode, "lanName");
                String lanCode = text(dubNode, "lanCode");
                boolean subOnly = intVal(dubNode, "type", 0) == 1;
                dubs.add(new Dub(id, lang.isBlank() ? "Original" : lang, lanCode, subOnly,
                        dubPriority(id, lang.isBlank() ? "Original" : lang, lanCode, details)));
            }
        }
        if (seen.add(subjectId)) {
            String lang = text(subjectData, "language");
            if (lang.isBlank()) lang = "Original";
            dubs.add(new Dub(subjectId, lang, "", false, dubPriority(subjectId, lang, "", details)));
        }
        dubs.sort(Comparator.comparingInt(Dub::priority).reversed());
        if (dubs.size() > 5) dubs = new ArrayList<>(dubs.subList(0, 5));
        return dubs;
    }

    private static int dubPriority(String id, String lang, String lanCode, Details details) {
        String lower = (lang + " " + lanCode).toLowerCase(Locale.ROOT);
        String code = lanCode == null ? "" : lanCode.trim().toLowerCase(Locale.ROOT);
        String originalCode = languageCodeOrEmpty(details.originalLanguage());
        String effectiveCode = code.isEmpty() && !"original".equalsIgnoreCase(lang)
                ? RivestreamProvider.languageCodeFrom(lang) : code;
        if (details.isAnime() && (effectiveCode.equals("ja") || lower.contains("original")
                || lower.contains("japanese"))) return 100;
        if (!originalCode.isEmpty() && effectiveCode.equals(originalCode)) return 100;
        if (effectiveCode.equals("en") || lower.contains("english")) return 90;
        if (lower.contains("original")) return 85;
        if (effectiveCode.equals("hi") || lower.contains("hindi")) return 80;
        if (effectiveCode.equals("ta") || lower.contains("tamil")) return 60;
        if (effectiveCode.equals("te") || lower.contains("telugu")) return 55;
        if (effectiveCode.equals("ml") || lower.contains("malayalam")) return 50;
        if (effectiveCode.equals("kn") || lower.contains("kannada")) return 45;
        return 20;
    }

    private static String languageCodeOrEmpty(String language) {
        if (language == null || language.isBlank()) return "";
        return RivestreamProvider.languageCodeFrom(language);
    }

    private List<StreamSource> getStreamLinks(String subjectId, int season, int episode,
                                              Details details, long tmdbId, long deadlineNanos) {
        JsonNode detailResponse = movieBoxRequest("GET",
                "/wefeed-mobile-bff/subject-api/get?subjectId=" + encode(subjectId), null, deadlineNanos);
        JsonNode subjectData = detailResponse == null ? null : detailResponse.get("data");
        if (subjectData == null || !subjectData.isObject()) return List.of();

        List<Dub> dubs = prioritizeDubs(subjectData, subjectId, details);
        int seNum = intVal(subjectData, "seNum", 0);

        if (season > 1 && seNum == 1) {
            Mapping mapped = resolveEpisodeMapping(tmdbId, details, season, episode);
            int absolute = mapped != null && mapped.absoluteEpisode() != 0
                    ? mapped.absoluteEpisode() : episode;
            return queryDubStreams(dubs, details, subjectData, 1, absolute, deadlineNanos);
        }

        List<StreamSource> sources = queryDubStreams(dubs, details, subjectData, season, episode,
                deadlineNanos);
        if (!sources.isEmpty() || season <= 1) return sources;

        Mapping mapped = resolveEpisodeMapping(tmdbId, details, season, episode);
        if (mapped == null) return List.of();
        if ((seNum == 0 || season > seNum) && mapped.absoluteEpisode() != episode) {
            return queryDubStreams(dubs, details, subjectData, 1, mapped.absoluteEpisode(),
                    deadlineNanos);
        }
        if (mapped.relativeEpisode() != episode) {
            return queryDubStreams(dubs, details, subjectData, season, mapped.relativeEpisode(),
                    deadlineNanos);
        }
        return List.of();
    }

    private List<StreamSource> queryDubStreams(List<Dub> dubs, Details details,
                                                JsonNode subjectData, int querySeason,
                                                int queryEpisode, long deadlineNanos) {
        for (Dub dub : dubs) {
            if (System.nanoTime() >= deadlineNanos) break;
            try {
                List<StreamSource> sources = extractDubStreams(dub, querySeason, queryEpisode,
                        details, subjectData, deadlineNanos);
                if (!sources.isEmpty()) return sources;
            } catch (Exception ignored) {
                // Try the next audio track; the caller logs a warning if none produces a source.
            }
        }
        return List.of();
    }

    private List<StreamSource> extractDubStreams(Dub dub, int season, int episode,
                                                  Details details, JsonNode primarySubjectData,
                                                  long deadlineNanos) {
        String sid = dub.id();
        boolean isMovie = season == 0 && episode == 0;
        boolean isTopDub = dub.priority() >= 80;
        String playPath = "/wefeed-mobile-bff/subject-api/play-info/v2?subjectId="
                + encode(sid) + "&se=" + season + "&ep=" + episode;

        JsonNode dubData;
        JsonNode playData;
        List<JsonNode> quickItems;
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        try {
            Future<JsonNode> dubDetailFuture = pool.submit(() -> {
                if (primarySubjectData != null && sid.equals(text(primarySubjectData, "subjectId"))) {
                    return primarySubjectData;
                }
                JsonNode response = movieBoxRequest("GET",
                        "/wefeed-mobile-bff/subject-api/get?subjectId=" + encode(sid), null,
                        deadlineNanos);
                return response == null ? null : response.get("data");
            });
            Future<JsonNode> playFuture = pool.submit(() -> {
                JsonNode response = movieBoxRequest("GET", playPath, null, deadlineNanos);
                return response == null ? null : response.get("data");
            });
            Future<List<JsonNode>> quickFuture = pool.submit(
                    () -> fetchQuickResources(sid, season, episode, isMovie, isTopDub, deadlineNanos));

            dubData = await(dubDetailFuture, deadlineNanos);
            H5Result h5 = fetchH5Play(sid, season, episode, extractDetailPath(dubData), deadlineNanos);
            playData = await(playFuture, deadlineNanos);
            quickItems = await(quickFuture, deadlineNanos);
            if (quickItems == null) quickItems = List.of();

            List<Entry> entries = new ArrayList<>();
            if (h5 != null) {
                String cdnHost = h5.mediaHost() == null || h5.mediaHost().isBlank()
                        || h5.mediaHost().contains("aoneroom.com")
                        ? "https://123moviesfree.club" : h5.mediaHost();
                String mediaReferer = cdnHost + "/";
                appendPlayStreamEntries(entries, h5.streams(), mediaReferer, "", false);
                // DASH/MKV rows are deliberately dropped: the player only understands hls/mp4.
            }
            if (playData != null) {
                appendPlayStreamEntries(entries, playData.get("streams"), "", "", false);
            }
            for (JsonNode item : quickItems) appendResourceEntries(entries, item, season, episode);

            boolean hasPlayable = entries.stream().anyMatch(entry -> !entry.isPreview());
            if (!isTopDub || hasPlayable) {
                return buildSources(entries);
            }

            if (!isMovie) {
                List<JsonNode> resources = fetchResourcesForSubject(sid, season, episode,
                        List.of(0, 1080, 720, 480), deadlineNanos);
                for (JsonNode item : resources) appendResourceEntries(entries, item, season, episode);
                if (entries.isEmpty() && primarySubjectData != null
                        && sid.equals(text(primarySubjectData, "subjectId"))) {
                    JsonNode detectors = primarySubjectData.get("resourceDetectors");
                    if (detectors != null && detectors.isArray()) {
                        for (JsonNode detector : detectors) {
                            if (detector == null || !detector.isObject()) continue;
                            JsonNode resolutionList = detector.get("resolutionList");
                            if (resolutionList != null && resolutionList.isArray()) {
                                for (JsonNode item : resolutionList) {
                                    appendResourceEntries(entries, item, season, episode);
                                }
                            }
                        }
                    }
                }
            }
            return buildSources(entries);
        } finally {
            pool.shutdownNow();
        }
    }

    private static <T> T await(Future<T> future, long deadlineNanos) {
        try {
            long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0) {
                future.cancel(true);
                return null;
            }
            return future.get(remaining, TimeUnit.NANOSECONDS);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            future.cancel(true);
            return null;
        }
    }

    private List<JsonNode> fetchQuickResources(String sid, int season, int episode,
                                               boolean isMovie, boolean isTopDub,
                                               long deadlineNanos) {
        if (isMovie) {
            JsonNode response = movieBoxRequest("GET",
                    "/wefeed-mobile-bff/subject-api/resource?subjectId=" + encode(sid)
                            + "&page=1&perPage=25", null, deadlineNanos);
            JsonNode data = response == null ? null : response.get("data");
            return toList(data == null ? null : data.get("list"));
        }
        int[] resolutions = isTopDub ? new int[] {0, 480, 720, 1080} : new int[] {0};
        List<JsonNode> combined = new ArrayList<>();
        for (int resolution : resolutions) {
            if (System.nanoTime() >= deadlineNanos) break;
            JsonNode response = movieBoxRequest("GET",
                    buildResourceV2Path(sid, season, episode, resolution), null, deadlineNanos);
            JsonNode data = response == null ? null : response.get("data");
            combined.addAll(toList(data == null ? null : data.get("list")));
        }
        return combined;
    }

    private String appendPlayStreamEntries(List<Entry> out, JsonNode list, String mediaReferer,
                                           String mediaOrigin, boolean forceDash) {
        String firstId = null;
        if (list == null || !list.isArray()) return null;
        for (JsonNode stream : list) {
            if (stream == null || !stream.isObject() || boolVal(stream, "vipLocked", false)) continue;
            String rawUrl = firstNonBlank(text(stream, "url"), text(stream, "playUrl"),
                    text(stream, "resourceLink"));
            String signCookie = text(stream, "signCookie");
            boolean isDash = forceDash
                    || "DASH".equalsIgnoreCase(text(stream, "format"))
                    || signCookie.matches("(?is).*(Edge-Cache-Cookie|CloudFront-Policy).*")
                    || rawUrl.matches("(?i)^https?://sbcdn\\d*\\..*");
            if (isDash) continue;
            String finalUrl = rawUrl;
            if (finalUrl.isEmpty() || isPlaceholderStream(finalUrl)) {
                String policy = extractPolicyResource(signCookie);
                if (policy != null) finalUrl = policy;
            }
            if (finalUrl.isEmpty() || isPlaceholderStream(finalUrl)) continue;
            String formatType = getFormatType(finalUrl, text(stream, "format"));
            if (!"MP4".equals(formatType) && !"HLS".equals(formatType)) continue;
            if (firstId == null) {
                String id = text(stream, "id");
                if (!id.isEmpty()) firstId = id;
            }
            String resolutionText = textOfAny(stream.get("resolutions"));
            if (resolutionText.isBlank()) resolutionText = textOfAny(stream.get("resolution"));
            out.add(new Entry(
                    finalUrl,
                    formatType,
                    parsePlayStreamResolution(resolutionText, finalUrl, 0),
                    longVal(stream, "size", 0),
                    signCookie.isEmpty() ? null : signCookie,
                    firstNonBlank(text(stream, "signHeaderKey"), text(stream, "sign_header_key"),
                            "Cookie"),
                    mediaReferer == null ? "" : mediaReferer,
                    mediaOrigin == null ? "" : mediaOrigin,
                    isPreviewStream(finalUrl)));
        }
        return firstId;
    }

    private String appendResourceEntries(List<Entry> out, JsonNode item, int season, int episode) {
        if (item == null || !item.isObject()) return null;
        String link = firstNonBlank(text(item, "resourceLink"), text(item, "downloadUrl"),
                text(item, "url"));
        if (link.isEmpty() || isPlaceholderStream(link)) return null;
        boolean filterEpisode = season > 0 || episode > 0;
        if (filterEpisode && item.get("se") != null && item.get("se").isNumber()
                && (intVal(item, "se", 0) != season || intVal(item, "ep", 0) != episode)) {
            return null;
        }
        String formatType = getFormatType(link, text(item, "format"));
        if (!"MP4".equals(formatType) && !"HLS".equals(formatType)) return null;
        String id = text(item, "resourceId");
        out.add(new Entry(link, formatType, parseQualityNumber(text(item, "resolution")),
                longVal(item, "size", 0), null, "Cookie", "", "", isPreviewStream(link)));
        return id.isEmpty() ? null : id;
    }

    private List<JsonNode> fetchResourcesForSubject(String subjectId, int season, int episode,
                                                    List<Integer> resList, long deadlineNanos) {
        boolean isMovie = season == 0 && episode == 0;
        if (isMovie) {
            JsonNode response = movieBoxRequest("GET",
                    "/wefeed-mobile-bff/subject-api/resource?subjectId=" + encode(subjectId)
                            + "&page=1&perPage=10", null, deadlineNanos);
            JsonNode data = response == null ? null : response.get("data");
            List<JsonNode> list = toList(data == null ? null : data.get("list"));
            if (!list.isEmpty()) return list;
            JsonNode v2 = movieBoxRequest("GET", buildResourceV2Path(subjectId, 0, 0, 0), null,
                    deadlineNanos);
            JsonNode v2Data = v2 == null ? null : v2.get("data");
            return toList(v2Data == null ? null : v2Data.get("list"));
        }

        List<Integer> resolutions = resList == null || resList.isEmpty()
                ? List.of(0, 1080, 720, 480) : resList;
        List<JsonNode> responses = new ArrayList<>();
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        try {
            List<Future<JsonNode>> futures = new ArrayList<>();
            for (int resolution : resolutions) {
                futures.add(pool.submit(() -> movieBoxRequest("GET",
                        buildResourceV2Path(subjectId, season, episode, resolution), null,
                        deadlineNanos)));
            }
            for (Future<JsonNode> future : futures) responses.add(await(future, deadlineNanos));
        } finally {
            pool.shutdownNow();
        }

        LinkedHashMap<String, JsonNode> byId = new LinkedHashMap<>();
        for (JsonNode response : responses) {
            JsonNode data = response == null ? null : response.get("data");
            JsonNode list = data == null ? null : data.get("list");
            if (list == null || !list.isArray()) continue;
            for (JsonNode item : list) {
                if (item == null || !item.isObject()) continue;
                if (intVal(item, "se", 0) != season || intVal(item, "ep", 0) != episode) continue;
                String key = firstNonBlank(text(item, "resourceId"), text(item, "resourceLink"),
                        text(item, "resolution") + ":" + text(item, "size"));
                JsonNode existing = byId.get(key);
                if (existing == null) {
                    byId.put(key, item);
                } else {
                    String existingLink = firstNonBlank(text(existing, "resourceLink"),
                            text(existing, "downloadUrl"), text(existing, "url"));
                    String newLink = firstNonBlank(text(item, "resourceLink"),
                            text(item, "downloadUrl"), text(item, "url"));
                    if ((existingLink.isEmpty() || isPlaceholderStream(existingLink))
                            && !newLink.isEmpty() && !isPlaceholderStream(newLink)) {
                        byId.put(key, item);
                    }
                }
            }
        }
        List<JsonNode> result = new ArrayList<>();
        for (JsonNode item : byId.values()) {
            if (System.nanoTime() >= deadlineNanos) break;
            JsonNode recovered = recoverResourceUrl(subjectId, item, deadlineNanos);
            if (recovered != null) result.add(recovered);
        }
        return result;
    }

    private JsonNode recoverResourceUrl(String subjectId, JsonNode item, long deadlineNanos) {
        try {
            String link = firstNonBlank(text(item, "resourceLink"), text(item, "downloadUrl"),
                    text(item, "url"));
            if (!link.isEmpty() && !isPlaceholderStream(link)) return item;
            String resourceId = text(item, "resourceId");
            if (resourceId.isEmpty()) return null;
            String postId = text(item, "postId");
            String rpPath = "/wefeed-mobile-bff/subject-api/resource-position/v2?subjectId="
                    + encode(subjectId) + "&resourceId=" + encode(resourceId)
                    + (postId.isEmpty() ? "" : "&postId=" + encode(postId))
                    + "&failUrl=" + encode(link)
                    + "&failCode=404&resourceNum=0&isVip=true";
            JsonNode rpResponse = movieBoxRequest("GET", rpPath, null, deadlineNanos);
            JsonNode rpData = rpResponse == null ? null : rpResponse.get("data");
            if (rpData == null) return null;
            JsonNode list = rpData.get("list");
            if (list != null && list.isArray()) {
                for (JsonNode candidate : list) {
                    if (candidate == null || !candidate.isObject()) continue;
                    String candidateLink = firstNonBlank(text(candidate, "resourceLink"),
                            text(candidate, "downloadUrl"), text(candidate, "url"));
                    if (resourceId.equals(text(candidate, "resourceId")) && !candidateLink.isEmpty()
                            && !isPlaceholderStream(candidateLink)) {
                        return candidate;
                    }
                }
            }
            int position = parseIntOrZero(text(rpData, "position"));
            if (position <= 0) return null;
            int page = Math.max(1, (int) Math.ceil(position / 10.0));
            String resolution = text(item, "resolution");
            String resFilter = resolution.isEmpty() ? "" : "&resolution=" + encode(resolution);
            String r1Path = "/wefeed-mobile-bff/subject-api/resource?subjectId="
                    + encode(subjectId) + "&page=" + page + "&perPage=10" + resFilter;
            JsonNode r1Response = movieBoxRequest("GET", r1Path, null, deadlineNanos);
            JsonNode r1Data = r1Response == null ? null : r1Response.get("data");
            JsonNode r1List = r1Data == null ? null : r1Data.get("list");
            if (r1List == null || !r1List.isArray()) return null;
            for (JsonNode candidate : r1List) {
                if (candidate == null || !candidate.isObject()) continue;
                String candidateLink = firstNonBlank(text(candidate, "resourceLink"),
                        text(candidate, "downloadUrl"), text(candidate, "url"));
                if (resourceId.equals(text(candidate, "resourceId")) && !candidateLink.isEmpty()
                        && !isPlaceholderStream(candidateLink)) {
                    return candidate;
                }
            }
            for (JsonNode candidate : r1List) {
                if (candidate == null || !candidate.isObject()) continue;
                String candidateLink = firstNonBlank(text(candidate, "resourceLink"),
                        text(candidate, "downloadUrl"), text(candidate, "url"));
                if (intVal(candidate, "se", 0) == intVal(item, "se", 0)
                        && intVal(candidate, "ep", 0) == intVal(item, "ep", 0)
                        && !candidateLink.isEmpty() && !isPlaceholderStream(candidateLink)) {
                    return candidate;
                }
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String buildResourceV2Path(String subjectId, int season, int episode,
                                              int resolution) {
        return "/wefeed-mobile-bff/subject-api/resource/v2?subjectId=" + encode(subjectId)
                + "&page=1&perPage=20&all=0&startPosition=1&endPosition=1&pagerMode=2&resolution="
                + resolution + "&se=" + encode(String.valueOf(season))
                + "&epFrom=" + encode(String.valueOf(episode))
                + "&epTo=" + encode(String.valueOf(episode)) + "&isVip=true";
    }

    private String extractDetailPath(JsonNode subjectData) {
        if (subjectData == null || !subjectData.isObject()) return "";
        String detailPath = text(subjectData, "detailPath");
        if (!detailPath.isBlank()) return detailPath.trim();
        String detailUrl = text(subjectData, "detailUrl").split("\\?", 2)[0].replaceAll("/+$", "");
        if (detailUrl.isEmpty()) return "";
        int index = detailUrl.lastIndexOf('/');
        return index == -1 ? detailUrl : detailUrl.substring(index + 1);
    }

    // --- H5 play -------------------------------------------------------------

    private H5Result fetchH5Play(String subjectId, int season, int episode, String detailPath,
                                 long deadlineNanos) {
        if (detailPath == null || detailPath.isBlank() || clock.millis() < h5DisabledUntil) return null;
        if (System.nanoTime() >= deadlineNanos) return null;
        return attemptH5(subjectId, season, episode, detailPath, true, deadlineNanos);
    }

    private H5Result attemptH5(String subjectId, int season, int episode, String detailPath,
                               boolean allowRefresh, long deadlineNanos) {
        String token = sessionToken(deadlineNanos);
        if (token.isBlank()) return null;
        int hostCount = Math.min(H5_HOST_POOL.size(), 2);
        int start = activeH5HostIndex.get();
        for (int i = 0; i < hostCount; i++) {
            long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0) return null;
            int offset = Math.floorMod(start + i, H5_HOST_POOL.size());
            String host = H5_HOST_POOL.get(offset);
            String playUrl = host + "/wefeed-h5api-bff/subject/play?subjectId="
                    + encode(subjectId) + "&se=" + encode(String.valueOf(season))
                    + "&ep=" + encode(String.valueOf(episode))
                    + "&detailPath=" + encode(detailPath)
                    + "&streamSignType=1&supportCodecs%5Bhevc%5D=1&supportCodecs%5Bh264%5D=1";
            String referer = host + "/movies/" + detailPath + "?id=" + encode(subjectId)
                    + "&type=/movie/detail&lang=en";
            LinkedHashMap<String, String> headers = new LinkedHashMap<>();
            headers.put("User-Agent", CHROME_UA);
            headers.put("Referer", referer);
            headers.put("Accept", "application/json");
            headers.put("x-client-info", "{\"timezone\":\"Asia/Kolkata\"}");
            headers.put("x-request-lang", "en");
            headers.put("x-vip-restrict", "0");
            headers.put("x-no-high-risk-restrict", "0");
            headers.put("x-source", "moviebox");
            headers.put("Authorization", "Bearer " + token);

            ProviderHttp.Response response;
            try {
                Duration timeout = Duration.ofNanos(Math.min(Duration.ofMillis(3800).toNanos(), remaining));
                response = http.send(new ProviderHttp.Request("GET", playUrl, headers, null,
                        timeout, MAX_RESPONSE_BYTES));
            } catch (Exception e) {
                continue;
            }
            int status = response.status();
            if (status == 401 && allowRefresh) {
                refreshSession(token, deadlineNanos);
                return attemptH5(subjectId, season, episode, detailPath, false, deadlineNanos);
            }
            if (!response.ok()) continue;
            JsonNode parsed = parseJson(response.text());
            if (parsed == null || !parsed.isObject()) continue;
            if (parsed.has("code") && parsed.get("code").isNumber()
                    && parsed.get("code").asInt() != 0) {
                String message = text(parsed, "message");
                if (isAuthMessage(message) && allowRefresh) {
                    refreshSession(token, deadlineNanos);
                    return attemptH5(subjectId, season, episode, detailPath, false, deadlineNanos);
                }
                continue;
            }
            activeH5HostIndex.set(offset);
            h5DisabledUntil = 0;
            JsonNode data = parsed.get("data");
            JsonNode streams = data == null ? null : data.get("streams");
            JsonNode dash = data == null ? null : data.get("dash");
            JsonNode captions = data == null ? null : data.get("captions");
            return new H5Result(streams, dash, captions, host);
        }
        h5DisabledUntil = clock.millis() + 60000;
        return null;
    }

    // --- mapping and helpers -------------------------------------------------

    private List<StreamSource> buildSources(List<Entry> rawEntries) {
        if (rawEntries.isEmpty()) return List.of();
        // Never serve a preview/trailer as the movie; an empty answer lets the next dub be tried.
        List<Entry> chosen = rawEntries.stream().filter(entry -> !entry.isPreview()).toList();
        if (chosen.isEmpty()) return List.of();

        String userAgent = identity().userAgent();
        LinkedHashMap<String, StreamSource> unique = new LinkedHashMap<>();
        for (Entry entry : chosen) {
            String quality = normalizeQualityLabel(entry.resNum());
            Map<String, String> headers = buildMediaHeaders(entry.url(), entry.signCookie(),
                    entry.signHeaderKey(), entry.mediaReferer(), entry.mediaOrigin(), userAgent);
            String format = "HLS".equals(entry.format()) ? "hls" : "mp4";
            String key = entry.url() + "\n" + headerKey(headers);
            unique.putIfAbsent(key, new StreamSource(quality, entry.url(), headers, format));
        }
        List<StreamSource> sources = new ArrayList<>(unique.values());
        sources.sort(Comparator.comparingInt(source -> StreamSourceUtils.qualityHeight(source.quality())));
        return sources;
    }

    static Map<String, String> buildMediaHeaders(String url, String signCookie, String signHeaderKey,
                                                 String mediaReferer, String mediaOrigin,
                                                 String identityUserAgent) {
        boolean isAdaptive = ADAPTIVE_URL.matcher(String.valueOf(url)).find();
        boolean isDirectMp4 = DIRECT_MP4_URL.matcher(String.valueOf(url)).find();
        boolean hasSign = signCookie != null && !signCookie.isEmpty();
        boolean hasReferer = mediaReferer != null && !mediaReferer.isEmpty();
        if (isDirectMp4 && !hasSign && !hasReferer) {
            return new LinkedHashMap<>();
        }
        LinkedHashMap<String, String> headers = new LinkedHashMap<>();
        headers.put("User-Agent", (isAdaptive || hasReferer) ? CHROME_UA : identityUserAgent);
        headers.put("Accept", "*/*");
        if (hasReferer) {
            headers.put("Referer", mediaReferer);
            if (mediaOrigin != null && !mediaOrigin.isEmpty()) headers.put("Origin", mediaOrigin);
        } else if (isAdaptive) {
            headers.put("Referer", DASH_STREAM_REFERER);
        }
        if (hasSign) {
            headers.put(signHeaderKey == null || signHeaderKey.isEmpty() ? "Cookie" : signHeaderKey,
                    signCookie);
        }
        return headers;
    }

    static String normalizeQualityLabel(int number) {
        if (number <= 0) return "auto";
        if (number >= 2160) return "2160p";
        return number + "p";
    }

    static String getFormatType(String url, String declared) {
        if (declared != null && !declared.isBlank()) {
            String format = declared.toUpperCase(Locale.ROOT);
            if (format.equals("DASH") || format.equals("HLS") || format.equals("MP4")
                    || format.equals("MKV")) {
                return format;
            }
        }
        String lower = String.valueOf(url).toLowerCase(Locale.ROOT);
        if (lower.contains(".mpd")) return "DASH";
        if (lower.contains(".m3u8")) return "HLS";
        if (lower.contains(".mkv")) return "MKV";
        if (lower.contains(".mp4")) return "MP4";
        return "MP4";
    }

    static boolean isPlaceholderStream(String url) {
        if (url == null || url.isEmpty()) return true;
        String lower = url.toLowerCase(Locale.ROOT);
        if (lower.contains("macdn.aoneroom.com") && lower.contains("/other/")) return true;
        if (lower.contains("b164fbfb4347792950bdfbfb563d39d9")) return true;
        if (lower.contains("1c7de0bd3393702d9191801f15f88f8d")) return true;
        if (lower.contains("9a0461bc39da389663bf3dbb17091d3f")) return true;
        return lower.matches(".*/notice\\.mp4(?:$|[?#]).*");
    }

    private static boolean isPreviewStream(String url) {
        return String.valueOf(url).toLowerCase(Locale.ROOT).contains("/preview/");
    }

    static int parseQualityNumber(String value) {
        Matcher matcher = Pattern.compile("(\\d{3,4})").matcher(String.valueOf(value));
        return matcher.find() ? Integer.parseInt(matcher.group(1)) : 0;
    }

    static int parsePlayStreamResolution(String resStr, String url, int fallback) {
        int top = 0;
        if (resStr != null) {
            for (String part : resStr.split(",")) {
                int number = parseQualityNumber(part);
                if (number > top) top = number;
            }
        }
        if (top == 0) top = fallback;
        Matcher low = LOW_CAP.matcher(String.valueOf(url));
        if (low.find()) {
            int lowCap = Integer.parseInt(low.group(1));
            if (lowCap > 0) top = top > 0 ? Math.min(top, lowCap) : lowCap;
        }
        return top;
    }

    private static String extractPolicyResource(String signCookie) {
        if (signCookie == null || signCookie.isEmpty()) return null;
        Matcher edge = Pattern.compile("Edge-Cache-Cookie=urlprefix=([^:;\\s]+)").matcher(signCookie);
        if (edge.find()) {
            try {
                String decoded = new String(decodeBase64Lenient(edge.group(1)), StandardCharsets.UTF_8)
                        .replaceAll("/+$", "");
                if (decoded.matches("(?i)^https?://.*")) return decoded + "/index.mpd";
            } catch (Exception ignored) {
            }
        }
        Matcher cf = Pattern.compile("CloudFront-Policy=([^;]+)").matcher(signCookie);
        if (cf.find()) {
            try {
                String raw = cf.group(1).replace("~", "/").replace("_", "=").replace("-", "+");
                JsonNode root = MAPPER.readTree(new String(decodeBase64Lenient(raw), StandardCharsets.UTF_8));
                JsonNode resource = root == null ? null : root.path("Statement").path(0).get("Resource");
                if (resource != null && resource.isString()) {
                    String trimmed = resource.asString("").replaceAll("[*/]+$", "");
                    return trimmed.matches("(?i).*\\.mpd$") ? trimmed : trimmed + "/index.mpd";
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    static byte[] decodeBase64Lenient(String input) {
        String clean = String.valueOf(input == null ? "" : input)
                .replace('-', '+').replace('_', '/').replaceAll("[^A-Za-z0-9+/=]", "");
        while (clean.length() % 4 != 0) clean += "=";
        return Base64.getDecoder().decode(clean);
    }

    private Mapping resolveEpisodeMapping(long tmdbId, Details details, int season, int episode) {
        try {
            int priorCount = 0;
            for (SeasonSummary summary : details.seasons()) {
                if (summary.seasonNumber() >= 1 && summary.seasonNumber() < season) {
                    priorCount += summary.episodeCount();
                }
            }
            TmdbClient.TmdbSeasonDetail seasonDetail = tmdb.tvSeason(tmdbId, season);
            List<TmdbClient.TmdbEpisode> episodes = seasonDetail == null || seasonDetail.episodes() == null
                    ? List.of() : seasonDetail.episodes();
            if (!episodes.isEmpty()) {
                int firstEpisodeNumber = episodeNumber(episodes.get(0));
                boolean continuous = firstEpisodeNumber > 1 && (priorCount == 0
                        || firstEpisodeNumber >= Math.max(2, (int) Math.floor(priorCount * 0.7)));
                if (continuous) {
                    int matchIndex = -1;
                    for (int i = 0; i < episodes.size(); i++) {
                        if (episodeNumber(episodes.get(i)) == episode) {
                            matchIndex = i;
                            break;
                        }
                    }
                    if (matchIndex != -1) return new Mapping(episode, matchIndex + 1);
                    if (episode >= 1 && episode <= episodes.size()) {
                        int absolute = episodeNumber(episodes.get(episode - 1));
                        return new Mapping(absolute > 0 ? absolute : priorCount + episode, episode);
                    }
                    if (episode >= firstEpisodeNumber || (priorCount > 0 && episode > priorCount)) {
                        return new Mapping(episode,
                                priorCount > 0 ? Math.max(1, episode - priorCount) : episode);
                    }
                    return new Mapping(priorCount + episode, episode);
                }
                if (episode >= 1 && episode <= episodes.size()) {
                    return new Mapping(priorCount + episode, episode);
                }
                if (priorCount > 0 && episode > priorCount) {
                    return new Mapping(episode, Math.max(1, episode - priorCount));
                }
                return new Mapping(priorCount + episode, episode);
            }
            if (priorCount > 0) {
                return new Mapping(episode > priorCount ? episode : priorCount + episode, episode);
            }
            return new Mapping(episode, episode);
        } catch (Exception e) {
            return null;
        }
    }

    private static int episodeNumber(TmdbClient.TmdbEpisode episode) {
        return episode == null || episode.episodeNumber() == null ? 0 : episode.episodeNumber();
    }

    // --- small JSON / string helpers -----------------------------------------

    private static String text(JsonNode node, String field) {
        if (node == null) return "";
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? "" : value.asString("");
    }

    private static String textOfAny(JsonNode value) {
        if (value == null || value.isNull()) return "";
        if (value.isArray()) {
            StringBuilder out = new StringBuilder();
            for (JsonNode item : value) {
                if (out.length() > 0) out.append(',');
                out.append(item == null || item.isNull() ? "" : item.asString(""));
            }
            return out.toString();
        }
        return value.asString("");
    }

    private static int intVal(JsonNode node, String field, int fallback) {
        if (node == null) return fallback;
        JsonNode value = node.get(field);
        return value == null || !value.isNumber() ? fallback : value.asInt();
    }

    private static long longVal(JsonNode node, String field, long fallback) {
        if (node == null) return fallback;
        JsonNode value = node.get(field);
        return value == null || !value.isNumber() ? fallback : value.asLong();
    }

    private static boolean boolVal(JsonNode node, String field, boolean fallback) {
        if (node == null) return fallback;
        JsonNode value = node.get(field);
        return value == null || !value.isBoolean() ? fallback : value.asBoolean();
    }

    private static int parseIntOrZero(String value) {
        if (value == null || value.isBlank()) return 0;
        Matcher matcher = Pattern.compile("\\d+").matcher(value);
        if (!matcher.find()) return 0;
        try {
            return Integer.parseInt(matcher.group());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String firstNonBlank(String... values) {
        return RivestreamProvider.firstNonBlank(values);
    }

    private static String encode(String value) {
        return java.net.URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8)
                .replace("+", "%20");
    }

    private static String headerKey(Map<String, String> headers) {
        List<String> parts = new ArrayList<>();
        headers.forEach((key, value) -> parts.add(key.toLowerCase(Locale.ROOT) + ":" + value));
        parts.sort(String::compareTo);
        return String.join("\n", parts);
    }

    // --- records -------------------------------------------------------------

    record Details(String title, String originalTitle, String year, String originalLanguage,
                   boolean isAnime, String tmdbId, List<SeasonSummary> seasons) {
    }

    record SeasonSummary(int seasonNumber, int episodeCount) {
    }

    record SessionIdentity(String deviceId, String gaid, String brand, String model,
                           String osVersion, String buildId, int versionCode, String spoofedIp,
                           String userAgent) {
    }

    record Dub(String id, String lang, String lanCode, boolean isSubOnly, int priority) {
    }

    record Entry(String url, String format, int resNum, long sizeBytes, String signCookie,
                 String signHeaderKey, String mediaReferer, String mediaOrigin, boolean isPreview) {
    }

    record H5Result(JsonNode streams, JsonNode dash, JsonNode captions, String mediaHost) {
    }

    record Mapping(int absoluteEpisode, int relativeEpisode) {
    }
}
