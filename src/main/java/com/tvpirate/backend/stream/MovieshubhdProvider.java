package com.tvpirate.backend.stream;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * MoviesHubHD's player network (VidNest). Nine provider endpoints answer with
 * AES-GCM encrypted JSON for a TMDB id; their HLS/MP4 links are probed before
 * they are returned. vault:provider-failover-and-expansion-2026-12-17#movieshubhd
 */
@ConditionalOnProperty(name = "app.providers.movieshubhd.enabled", havingValue = "true")
@Component
public class MovieshubhdProvider implements StreamProvider {

    private static final Logger log = LoggerFactory.getLogger(MovieshubhdProvider.class);

    private static final String VN_API = "https://promox.vidnest.fun";
    private static final String VN_SECRET = "K3p8vQ2mX9rL5wZ0fN7bG1sH4tJ6dC9_y8S3wM1nQ5pL2";
    private static final String VN_ALPHA =
            "RB0fpH8ZEyVLkv7c2i6MAJ5u3IKFDxlS1NTsnGaqmXYdUrtzjwObCgQP94hoeW+/";
    private static final String B64URL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";
    /** Provider paths from the reference plugin; order only matters for ties. */
    private static final List<String> PROVIDERS = List.of(
            "allmovies", "nextgencloudfabric", "onehd", "flixhq", "rpmvid",
            "vidzee", "ophim", "yflix", "rogflix");
    private static final Pattern EMBED = Pattern.compile("(?i)/embed[/.]|embed\\.php");
    private static final Pattern FOUR_K = Pattern.compile("(?i)\\b(?:4k|2160p?)\\b");
    private static final Pattern HEIGHT_WORD = Pattern.compile("(?i)\\b(1080|720|480|360)p?\\b");
    private static final Pattern RESOLUTION_LINE = Pattern.compile("#EXT-X-STREAM-INF[^\\r\\n]*",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SKIPPED_HEADER =
            Pattern.compile("(?i)^(connection|accept|accept-encoding|host|content-length)$");
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Duration FETCH_TIMEOUT = Duration.ofSeconds(14);
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(9);
    private static final long TOTAL_BUDGET_MILLIS = 15_000;
    private static final int MAX_ROWS = 10;

    private final ProviderHttp http;

    public MovieshubhdProvider(ProviderHttp http) {
        this.http = http;
    }

    @Override
    public String name() {
        return "movieshubhd";
    }

    @Override
    public List<StreamSource> resolve(ResolveRequest request) {
        long tmdbId = request.tmdbId();
        try {
            String path = request.isMovie()
                    ? "/movie/" + tmdbId
                    : "/tv/" + tmdbId + "/" + orOne(request.season()) + "/" + orOne(request.episode());
            List<JsonNode> answers = fetchAll(path);
            if (answers.isEmpty()) {
                log.warn("movieshubhd returned no usable sources for tmdb {}", tmdbId);
                return List.of();
            }

            LinkedHashMap<String, Candidate> candidates = new LinkedHashMap<>();
            for (JsonNode answer : answers) collectRows(answer, candidates);
            if (candidates.isEmpty()) {
                log.warn("movieshubhd returned no usable sources for tmdb {}", tmdbId);
                return List.of();
            }

            List<Verified> verified = new ArrayList<>();
            List<Candidate> list = new ArrayList<>(candidates.values());
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<ProbeResult>> probes = new ArrayList<>();
                for (Candidate candidate : list) {
                    probes.add(pool.submit(() -> probe(candidate)));
                }
                for (int i = 0; i < list.size(); i++) {
                    ProbeResult result;
                    try {
                        result = probes.get(i).get(PROBE_TIMEOUT.toMillis() + 2000, TimeUnit.MILLISECONDS);
                    } catch (TimeoutException e) {
                        probes.get(i).cancel(true);
                        result = ProbeResult.UNKNOWN;
                    } catch (ExecutionException | InterruptedException e) {
                        if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                        result = ProbeResult.UNKNOWN;
                    }
                    if (result.verdict() == Verdict.OK && isPlayableFormat(result.format())) {
                        verified.add(new Verified(list.get(i), result.format(), i));
                    }
                }
            }
            if (verified.isEmpty()) {
                log.warn("movieshubhd returned no usable sources for tmdb {}", tmdbId);
                return List.of();
            }

            verified.sort(Comparator
                    .comparingInt((Verified value) -> languageRank(value.candidate().language()))
                    .thenComparingInt(value -> StreamSourceUtils.qualityHeight(value.candidate().quality()))
                    .thenComparingInt(Verified::order));
            List<StreamSource> result = new ArrayList<>();
            for (Verified value : verified) {
                if (result.size() >= MAX_ROWS) break;
                Candidate candidate = value.candidate();
                result.add(new StreamSource(candidate.quality(), candidate.url(),
                        candidate.headers(), value.format()));
            }
            return result;
        } catch (ProviderHttp.ProviderHttpException e) {
            log.warn("movieshubhd resolve failed for tmdb {} ({})", tmdbId, e.getMessage());
            return List.of();
        } catch (Exception e) {
            log.warn("movieshubhd resolve failed for tmdb {} ({})", tmdbId, e.getClass().getSimpleName());
            return List.of();
        }
    }

    // --- fetch and decrypt all VidNest providers in parallel ------------------

    private List<JsonNode> fetchAll(String path) {
        List<JsonNode> answers = new ArrayList<>();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TOTAL_BUDGET_MILLIS);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<JsonNode>> futures = new ArrayList<>();
            for (String provider : PROVIDERS) {
                futures.add(pool.submit(() -> fetchOne(provider, path)));
            }
            for (Future<JsonNode> future : futures) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    future.cancel(true);
                    continue;
                }
                try {
                    JsonNode node = future.get(remaining, TimeUnit.NANOSECONDS);
                    if (node != null) answers.add(node);
                } catch (TimeoutException e) {
                    future.cancel(true);
                } catch (ExecutionException | InterruptedException e) {
                    if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                }
            }
        }
        return answers;
    }

    private JsonNode fetchOne(String provider, String path) {
        try {
            String nonce = nonce();
            String url = VN_API + "/" + provider + path + "?_n=" + nonce;
            Map<String, String> headers = Map.of(
                    "User-Agent", USER_AGENT,
                    "Referer", "https://vidnest.fun/",
                    "Origin", "https://vidnest.fun");
            ProviderHttp.Response response = http.send(new ProviderHttp.Request(
                    "GET", url, headers, null, FETCH_TIMEOUT, 2_000_000));
            if (!response.ok()) return null;
            JsonNode root = MAPPER.readTree(response.text());
            if (root == null || !root.isObject()) return null;
            JsonNode body = root;
            if (root.path("v").asInt() == 2 && root.path("d").isString()) {
                body = decryptV2(root.get("d").asString(), root.path("n").asString());
            } else if (root.path("encrypted").asBoolean() && root.path("data").isString()) {
                body = MAPPER.readTree(decodeAlphabetBase64(root.get("data").asString()));
            }
            return body != null && body.isObject() ? body : null;
        } catch (Exception e) {
            return null;
        }
    }

    static JsonNode decryptV2(String data, String n) {
        try {
            byte[] raw = decodeBase64UrlLoose(data);
            if (raw.length < 28) return null;
            byte[] iv = Arrays.copyOfRange(raw, 0, 12);
            byte[] sealed = Arrays.copyOfRange(raw, 12, raw.length);
            byte[] key = MessageDigest.getInstance("SHA-256")
                    .digest((n + "|" + VN_SECRET).getBytes(StandardCharsets.UTF_8));
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            return MAPPER.readTree(cipher.doFinal(sealed));
        } catch (Exception e) {
            return null;
        }
    }

    static String decodeAlphabetBase64(String data) {
        int[] map = new int[128];
        Arrays.fill(map, -1);
        for (int i = 0; i < VN_ALPHA.length(); i++) map[VN_ALPHA.charAt(i)] = i;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int buffer = 0;
        int bits = 0;
        for (int i = 0; i < data.length(); i++) {
            char c = data.charAt(i);
            int value = c < 128 ? map[c] : -1;
            if (value < 0) continue;
            buffer = (buffer << 6) | value;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out.write((buffer >> bits) & 0xFF);
            }
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static byte[] decodeBase64UrlLoose(String value) {
        String normalized = value.replace('-', '+').replace('_', '/');
        int remainder = normalized.length() % 4;
        if (remainder > 0) normalized = normalized + "=".repeat(4 - remainder);
        return Base64.getDecoder().decode(normalized);
    }

    private static String nonce() {
        StringBuilder builder = new StringBuilder(22);
        for (int i = 0; i < 22; i++) {
            builder.append(B64URL.charAt(RANDOM.nextInt(B64URL.length())));
        }
        return builder.toString();
    }

    // --- turn provider JSON into candidates ------------------------------------

    private void collectRows(JsonNode root, LinkedHashMap<String, Candidate> out) {
        Map<String, String> topHeaders = headersObject(root.get("headers"));
        addRow(root, topHeaders, out);
        for (String field : List.of("streams", "sources")) {
            JsonNode array = root.get(field);
            if (array == null || !array.isArray()) continue;
            for (JsonNode row : array) addRow(row, topHeaders, out);
        }
        JsonNode playlist = root.path("data").path("stream").path("playlist");
        if (playlist.isString() && !playlist.asString("").isBlank()) {
            Candidate candidate = toCandidate(playlist.asString(""), "", "auto", "hls", topHeaders);
            if (candidate != null) out.putIfAbsent(keyOf(candidate), candidate);
        }
    }

    private void addRow(JsonNode row, Map<String, String> topHeaders, LinkedHashMap<String, Candidate> out) {
        if (row == null || !row.isObject()) return;
        String url = text(row, "url");
        if (url.isEmpty()) return;
        Map<String, String> fallback = row.has("headers") && row.get("headers").isObject()
                ? headersObject(row.get("headers")) : topHeaders;
        Candidate candidate = toCandidate(url, text(row, "language"), text(row, "quality"),
                text(row, "type"), fallback);
        if (candidate != null) out.putIfAbsent(keyOf(candidate), candidate);
    }

    private static Candidate toCandidate(String rawUrl, String rawLanguage, String rawQuality,
                                         String rawType, Map<String, String> rawHeaders) {
        String url = rawUrl == null ? "" : rawUrl.trim();
        if (!isHttpUrl(url) || EMBED.matcher(url).find()) return null;
        String type = rawType == null ? "" : rawType.toLowerCase(Locale.ROOT);
        if (type.contains("dash") || type.contains("mpd") || type.contains("mkv")) return null;
        String language = rawLanguage == null ? "" : rawLanguage.trim();
        if (language.equalsIgnoreCase("original")) language = "";
        String quality = qualityOf((rawQuality == null ? "" : rawQuality) + " " + url);
        return new Candidate(url, language, quality, cleanHeaders(rawHeaders));
    }

    /** Mirrors the plugin's qualityOf: explicit 4K first, else the first 1080/720/480/360 token. */
    static String qualityOf(String text) {
        String value = text == null ? "" : text;
        if (FOUR_K.matcher(value).find()) return "2160p";
        Matcher matcher = HEIGHT_WORD.matcher(value);
        return matcher.find() ? matcher.group(1) + "p" : "auto";
    }

    private static Map<String, String> cleanHeaders(Map<String, String> raw) {
        LinkedHashMap<String, String> cleaned = new LinkedHashMap<>();
        if (raw != null) {
            for (Map.Entry<String, String> entry : raw.entrySet()) {
                String key = entry.getKey() == null ? "" : entry.getKey().trim();
                if (key.isEmpty() || entry.getValue() == null || SKIPPED_HEADER.matcher(key).matches()) continue;
                String value = entry.getValue().trim();
                if (key.equalsIgnoreCase("Origin")) value = value.replaceAll("/+$", "");
                cleaned.put(key, value);
            }
        }
        boolean hasUserAgent = cleaned.keySet().stream().anyMatch(key -> key.equalsIgnoreCase("User-Agent"));
        if (!hasUserAgent) cleaned.put("User-Agent", USER_AGENT);
        return cleaned;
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

    // --- cheap validation ------------------------------------------------------

    private ProbeResult probe(Candidate candidate) {
        try {
            Map<String, String> headers = new LinkedHashMap<>(candidate.headers());
            headers.put("Range", "bytes=0-2047");
            ProviderHttp.Response response;
            try {
                response = http.send(new ProviderHttp.Request(
                        "GET", candidate.url(), headers, null, PROBE_TIMEOUT, 400_000));
            } catch (ProviderHttp.ProviderHttpException e) {
                return ProbeResult.UNKNOWN;
            }
            int status = response.status();
            if (status == 200 || status == 206) {
                byte[] body = response.body() == null ? new byte[0] : response.body();
                String text = stripLeading(new String(body, StandardCharsets.UTF_8));
                if (text.startsWith("#EXTM3U")) {
                    if (RESOLUTION_LINE.matcher(text).find()) {
                        String child = firstVariant(text, response.finalUrl());
                        if (child != null) {
                            try {
                                ProviderHttp.Response childResponse = http.send(new ProviderHttp.Request(
                                        "GET", child, candidate.headers(), null, PROBE_TIMEOUT, 200_000));
                                int childStatus = childResponse.status();
                                if (childStatus == 404 || childStatus == 410 || childStatus >= 500) {
                                    return ProbeResult.DEAD;
                                }
                                if ((childStatus == 200 || childStatus == 206)
                                        && !stripLeading(childResponse.text()).startsWith("#EXTM3U")) {
                                    return ProbeResult.DEAD;
                                }
                            } catch (ProviderHttp.ProviderHttpException ignored) {
                                // no verdict from the child; keep the master
                            }
                        }
                    }
                    return new ProbeResult(Verdict.OK, "hls");
                }
                if (text.contains("<MPD")) return new ProbeResult(Verdict.OK, "dash");
                if (text.startsWith("<") || text.regionMatches(true, 0, "<!doctype", 0, 9)) {
                    return ProbeResult.DEAD;
                }
                if (isMkv(body) || isPng(body)) return ProbeResult.DEAD;
                return new ProbeResult(Verdict.OK, "mp4");
            }
            if (status == 401 || status == 403 || status == 426 || status == 427 || status == 429) {
                return ProbeResult.UNKNOWN;
            }
            return ProbeResult.DEAD;
        } catch (Exception e) {
            return ProbeResult.UNKNOWN;
        }
    }

    private static String firstVariant(String playlist, String playlistUrl) {
        String[] lines = playlist.split("\\r?\\n");
        for (int i = 0; i < lines.length; i++) {
            if (!lines[i].toUpperCase(Locale.ROOT).startsWith("#EXT-X-STREAM-INF")) continue;
            for (int j = i + 1; j < lines.length; j++) {
                String line = lines[j].trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                try {
                    return URI.create(playlistUrl).resolve(line).toString();
                } catch (IllegalArgumentException e) {
                    return null;
                }
            }
        }
        return null;
    }

    private static boolean isPlayableFormat(String format) {
        return "hls".equals(format) || "mp4".equals(format);
    }

    private static boolean isMkv(byte[] body) {
        return body.length >= 4 && body[0] == 0x1A && body[1] == 0x45
                && (body[2] & 0xFF) == 0xDF && (body[3] & 0xFF) == 0xA3;
    }

    private static boolean isPng(byte[] body) {
        return body.length >= 4 && (body[0] & 0xFF) == 0x89 && body[1] == 0x50
                && body[2] == 0x4E && body[3] == 0x47;
    }

    private static String stripLeading(String text) {
        int index = 0;
        if (text.startsWith("\uFEFF")) index = 1;
        while (index < text.length() && Character.isWhitespace(text.charAt(index))) index++;
        return text.substring(index);
    }

    // --- small helpers ---------------------------------------------------------

    private static int languageRank(String language) {
        String value = language == null ? "" : language.toLowerCase(Locale.ROOT);
        if (value.isEmpty() || value.contains("english") || value.contains("original")) return 0;
        if (value.contains("multi") || value.contains("dual")) return 1;
        return 2;
    }

    private static String keyOf(Candidate candidate) {
        return candidate.url() + "\n" + candidate.headers();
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

    private enum Verdict { OK, UNKNOWN, DEAD }

    private record Candidate(String url, String language, String quality, Map<String, String> headers) {}

    private record ProbeResult(Verdict verdict, String format) {
        static final ProbeResult UNKNOWN = new ProbeResult(Verdict.UNKNOWN, null);
        static final ProbeResult DEAD = new ProbeResult(Verdict.DEAD, null);
    }

    private record Verified(Candidate candidate, String format, int order) {}
}
