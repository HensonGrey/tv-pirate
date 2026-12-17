package com.tvpirate.backend.stream;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.tvpirate.backend.stream.StreamProvider.ResolveRequest;
import com.tvpirate.backend.stream.StreamProvider.StreamSource;
import com.tvpirate.backend.tmdb.TmdbClient;
import com.tvpirate.backend.tmdb.TmdbClient.TmdbMovieDetail;
import com.tvpirate.backend.tmdb.TmdbClient.TmdbSeasonSummary;
import com.tvpirate.backend.tmdb.TmdbClient.TmdbTvDetail;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Castle VIP: a title-search API whose responses are AES-128-CBC encrypted
 * ({@code api.hlowb.com}). Callers pick the right row by title, year and type,
 * then ask for an episode's audio track(s). Free rows top out at 720p.
 * vault:provider-failover-and-expansion-2026-12-17#castle
 */
@ConditionalOnProperty(name = "app.providers.castle.enabled", havingValue = "true")
@Component
public class CastleProvider implements StreamProvider {

    private static final Logger log = LoggerFactory.getLogger(CastleProvider.class);

    static final String BASE = "https://api.hlowb.com";
    private static final String PKG = "com.external.castle";
    private static final String CHANNEL = "IndiaA";
    private static final String CLIENT = "1";
    private static final String LANG = "en-US";
    private static final String SECRET_SALT = "T!BgJB";
    private static final String APK_SIGN_KEY = "ED0955EB04E67A1D9F3305B95454FED485261475";
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36";
    private static final Map<String, String> API_HEADERS = Map.of(
            "User-Agent", "okhttp/4.9.3",
            "Accept", "application/json",
            "Accept-Language", "en-US,en;q=0.9",
            "Referer", BASE);
    private static final Map<String, String> PLAYBACK_HEADERS = playbackHeaders();
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final Duration API_TIMEOUT = Duration.ofSeconds(10);
    private static final Pattern LARGE_ID = Pattern.compile(":\\s*(\\d{15,})\\b");
    private static final Pattern SEQUEL = Pattern.compile(
            "(?i)\\b(2|3|4|5|6|7|8|9|10|ii|iii|iv|v|vi|part\\s*\\d+|chapter\\s*\\d+)\\b");
    private static final Pattern URL_QUALITY = Pattern.compile("/(?:hls|hls_mps)/[^/]+/(\\d{3,4})/");
    private static final Pattern NON_ALNUM = Pattern.compile("[^a-z0-9\\s]");
    private static final List<String> STOP_WORDS = List.of("the", "a", "an", "of", "and", "in", "to", "for");
    private static final List<String> ADULT_WORDS = List.of(
            "erotic", "adult", "18+", "nsfw", "softcore", "porn", "xxx");

    private final ProviderHttp http;
    private final TmdbClient tmdb;

    public CastleProvider(ProviderHttp http, TmdbClient tmdb) {
        this.http = http;
        this.tmdb = tmdb;
    }

    @Override
    public String name() {
        return "castle";
    }

    @Override
    public List<StreamSource> resolve(ResolveRequest request) {
        long tmdbId = request.tmdbId();
        try {
            TmdbInfo info = tmdbInfo(request);
            if (info == null || info.title().isBlank()) {
                log.warn("castle has no TMDB metadata for tmdb {}", tmdbId);
                return List.of();
            }
            String secKey = securityKey();
            if (secKey == null) {
                log.warn("castle returned no security key for tmdb {}", tmdbId);
                return List.of();
            }
            String movieId = findMovieId(secKey, info, request);
            if (movieId == null) {
                log.warn("castle found no matching title for tmdb {}", tmdbId);
                return List.of();
            }
            JsonNode details = getDetails(secKey, movieId);
            if (details == null) {
                log.warn("castle returned no details for tmdb {}", tmdbId);
                return List.of();
            }

            String episodeMovieId = movieId;
            JsonNode episodes = details.path("episodes");
            if (request.isMovie()) {
                if (!episodes.isArray() || episodes.isEmpty()) return List.of();
                return sourcesForEpisode(secKey, episodeMovieId, episodes.get(0));
            }

            int season = request.season() == null ? 1 : request.season();
            int episode = request.episode() == null ? 1 : request.episode();
            JsonNode seasons = details.path("seasons");
            if (seasons.isArray() && !seasons.isEmpty()) {
                JsonNode matchedSeason = null;
                for (JsonNode candidate : seasons) {
                    if (candidate.path("number").asInt(-1) == season) {
                        matchedSeason = candidate;
                        break;
                    }
                }
                if (matchedSeason == null) {
                    log.warn("castle has no season {} for tmdb {}", season, tmdbId);
                    return List.of();
                }
                String seasonMovieId = text(matchedSeason, "movieId");
                if (!seasonMovieId.isBlank() && !seasonMovieId.equals(episodeMovieId)) {
                    episodeMovieId = seasonMovieId;
                    details = getDetails(secKey, episodeMovieId);
                    if (details == null) return List.of();
                    episodes = details.path("episodes");
                }
            } else if (season > 1) {
                log.warn("castle has no season {} for tmdb {}", season, tmdbId);
                return List.of();
            }
            JsonNode matchedEpisode = null;
            if (episodes.isArray()) {
                for (JsonNode candidate : episodes) {
                    if (candidate.path("number").asInt(-1) == episode) {
                        matchedEpisode = candidate;
                        break;
                    }
                }
            }
            if (matchedEpisode == null) {
                log.warn("castle has no S{}E{} for tmdb {}", season, episode, tmdbId);
                return List.of();
            }
            return sourcesForEpisode(secKey, episodeMovieId, matchedEpisode);
        } catch (ProviderHttp.ProviderHttpException e) {
            log.warn("castle resolve failed for tmdb {} ({})", tmdbId, e.getMessage());
            return List.of();
        } catch (Exception e) {
            log.warn("castle resolve failed for tmdb {} ({})", tmdbId, e.getClass().getSimpleName());
            return List.of();
        }
    }

    // --- metadata and title matching ------------------------------------------

    private TmdbInfo tmdbInfo(ResolveRequest request) {
        if (request.isMovie()) {
            TmdbMovieDetail detail = tmdb.movieDetail(request.tmdbId());
            if (detail == null) return null;
            String title = firstNonBlank(detail.title(), detail.originalTitle());
            boolean anime = detail.genres() != null
                    && detail.genres().stream().anyMatch(genre -> genre.id() == 16)
                    || "ja".equalsIgnoreCase(detail.originalLanguage());
            return new TmdbInfo(title, yearOf(detail.releaseDate()), detail.originalLanguage(), anime, List.of());
        }
        TmdbTvDetail detail = tmdb.tvDetail(request.tmdbId());
        if (detail == null) return null;
        String title = firstNonBlank(detail.name(), detail.originalName());
        boolean animated = detail.genres() != null
                && detail.genres().stream().anyMatch(genre -> genre.id() == 16);
        boolean anime = animated || "ja".equalsIgnoreCase(detail.originalLanguage());
        List<TmdbSeasonSummary> seasons = detail.seasons() == null ? List.of() : detail.seasons();
        return new TmdbInfo(title, yearOf(detail.firstAirDate()), detail.originalLanguage(), anime, seasons);
    }

    private String findMovieId(String secKey, TmdbInfo info, ResolveRequest request) {
        String id = pickBest(search(secKey, info.title()), info, !request.isMovie());
        if (id == null && info.title().contains(":")) {
            String shortTitle = info.title().substring(0, info.title().indexOf(':')).trim();
            if (!shortTitle.isEmpty()) id = pickBest(search(secKey, shortTitle), info, !request.isMovie());
        }
        return id;
    }

    private static String pickBest(JsonNode response, TmdbInfo info, boolean tvRequest) {
        if (response == null) return null;
        JsonNode block = dataBlock(response);
        JsonNode rows = block.get("rows");
        if (rows == null || !rows.isArray()) return null;
        String bestId = null;
        int bestScore = 0;
        for (JsonNode row : rows) {
            String id = firstNonBlank(text(row, "id"), text(row, "redirectId"), text(row, "redirectIdStr"));
            if (id.isEmpty()) continue;
            int score = scoreRow(row, info, tvRequest);
            if (score > bestScore) {
                bestScore = score;
                bestId = id;
            }
        }
        return bestScore >= 50 ? bestId : null;
    }

    private static int scoreRow(JsonNode row, TmdbInfo info, boolean tvRequest) {
        String targetClean = cleanTitle(info.title());
        String candClean = cleanTitle(firstNonBlank(text(row, "title"), text(row, "name")));
        if (targetClean.isEmpty() || candClean.isEmpty()) return -999;
        if (isAdultRow(row)) return -999;

        List<String> targetWords = words(targetClean);
        List<String> candWords = words(candClean);
        int matchedTarget = 0;
        for (String word : targetWords) if (candWords.contains(word)) matchedTarget++;
        int matchedCand = 0;
        for (String word : candWords) if (targetWords.contains(word)) matchedCand++;
        double targetRatio = (double) matchedTarget / targetWords.size();
        double candRatio = (double) matchedCand / candWords.size();

        int score = 0;
        if (candClean.equals(targetClean)) {
            score += 100;
        } else if (targetRatio >= 0.8 && candRatio >= 0.75
                && (targetWords.size() > 2 || candWords.size() == targetWords.size())) {
            score += 65;
        } else {
            return -999;
        }
        if (!sequelMarker(targetClean).equals(sequelMarker(candClean))) return -999;

        int movieType = row.path("movieType").asInt(0);
        String typeName = text(row, "movieTypeName").toLowerCase(Locale.ROOT);
        boolean rowTv = movieType == 1 || typeName.equals("tv shows");
        boolean rowMovie = movieType == 2 || typeName.equals("movies");
        boolean rowAnime = movieType == 5;
        if (!rowAnime && row.path("tags").isArray()) {
            for (JsonNode tag : row.path("tags")) {
                String value = tag.asString("").toLowerCase(Locale.ROOT);
                if (value.contains("animation") || value.contains("anime") || value.contains("cartoon")) {
                    rowAnime = true;
                    break;
                }
            }
        }
        if (!tvRequest && rowTv) return -999;
        if (tvRequest && rowMovie) return -999;
        if (!tvRequest && rowMovie) score += 25;
        if (tvRequest && rowTv) score += 25;

        String titleLower = firstNonBlank(text(row, "title"), text(row, "name")).toLowerCase(Locale.ROOT);
        String intro = text(row, "briefIntroduction").toLowerCase(Locale.ROOT);
        boolean liveAction = intro.contains("live-action") || intro.contains("live action")
                || titleLower.contains("live action") || titleLower.contains("live-action");
        if (info.isAnime()) {
            if (rowAnime) score += 60;
            if (liveAction) score -= 150;
            if (arrayContains(row.get("languages"), "Japanese")) score += 30;
            if (arrayContains(row.get("countries"), "Japan")) score += 20;
        } else {
            if (liveAction) score += 60;
            if (rowAnime) score -= 120;
        }

        Integer rowYear = rowYear(row);
        if (info.year() > 0 && rowYear != null) {
            if (!tvRequest) {
                int diff = Math.abs(rowYear - info.year());
                if (diff <= 1) score += 35;
                else if (diff > 2) return -999;
            } else {
                if (rowYear >= info.year() - 1) score += 20;
                else if (rowYear < info.year() - 2) return -999;
            }
        }
        return score;
    }

    private static Integer rowYear(JsonNode row) {
        int direct = row.path("year").asInt(0);
        if (direct >= 1900 && direct <= 2100) return direct;
        long publishTime = row.path("publishTime").asLong(0);
        if (publishTime > 100_000_000_000L) {
            return Instant.ofEpochMilli(publishTime).atZone(ZoneOffset.UTC).getYear();
        }
        return null;
    }

    private static boolean isAdultRow(JsonNode row) {
        if (row.path("tags").isArray()) {
            for (JsonNode tag : row.path("tags")) {
                String value = tag.asString("").toLowerCase(Locale.ROOT);
                for (String word : ADULT_WORDS) if (value.contains(word)) return true;
            }
        }
        String typeName = text(row, "movieTypeName").toLowerCase(Locale.ROOT);
        for (String word : ADULT_WORDS) if (typeName.contains(word)) return true;
        return false;
    }

    private static boolean arrayContains(JsonNode array, String value) {
        if (array == null || !array.isArray()) return false;
        for (JsonNode item : array) if (value.equals(item.asString(""))) return true;
        return false;
    }

    private static String sequelMarker(String text) {
        Matcher matcher = SEQUEL.matcher(text);
        return matcher.find() ? matcher.group(0).replaceAll("\\s+", "").toLowerCase(Locale.ROOT) : "";
    }

    private static String cleanTitle(String value) {
        return String.valueOf(value == null ? "" : value).toLowerCase(Locale.ROOT)
                .replace("&", " and ")
                .replaceAll("[^a-z0-9\\s]", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private static List<String> words(String cleaned) {
        List<String> result = new ArrayList<>();
        for (String word : cleaned.split(" ")) {
            if (!word.isEmpty() && !STOP_WORDS.contains(word)) result.add(word);
        }
        if (result.isEmpty()) {
            for (String word : cleaned.split(" ")) if (!word.isEmpty()) result.add(word);
        }
        return result;
    }

    // --- Castle API calls ------------------------------------------------------

    private String securityKey() {
        ProviderHttp.Response response = http.send(new ProviderHttp.Request(
                "GET", BASE + "/v0.1/system/getSecurityKey/1?channel=" + CHANNEL + "&clientType=" + CLIENT
                        + "&lang=" + LANG,
                API_HEADERS, null, API_TIMEOUT, 100_000));
        if (!response.ok()) return null;
        JsonNode root = MAPPER.readTree(response.text());
        if (root == null || root.path("code").asInt(0) != 200 || !root.path("data").isString()) return null;
        return root.path("data").asString("");
    }

    private JsonNode search(String secKey, String keyword) {
        String url = BASE + "/film-api/v1.1.0/movie/searchByKeyword?channel=" + CHANNEL
                + "&clientType=" + CLIENT + "&keyword=" + urlEncode(keyword)
                + "&lang=" + LANG + "&mode=1&packageName=" + PKG + "&page=1&size=30";
        return decodeApi(responseText(http.send(new ProviderHttp.Request(
                "GET", url, API_HEADERS, null, API_TIMEOUT, 3_000_000))), secKey);
    }

    private JsonNode getDetails(String secKey, String movieId) {
        String url = BASE + "/film-api/v1.9.9/movie?channel=" + CHANNEL + "&clientType=" + CLIENT
                + "&lang=" + LANG + "&movieId=" + movieId + "&packageName=" + PKG;
        JsonNode root = decodeApi(responseText(http.send(new ProviderHttp.Request(
                "GET", url, API_HEADERS, null, API_TIMEOUT, 3_000_000))), secKey);
        return root == null ? null : dataBlock(root);
    }

    private JsonNode getVideo(String secKey, String movieId, String episodeId, String languageId,
                              String resolution) {
        String url = BASE + "/film-api/v2.0.1/movie/getVideo2?clientType=" + CLIENT
                + "&packageName=" + PKG + "&channel=" + CHANNEL + "&lang=" + LANG;
        StringBuilder body = new StringBuilder("{");
        body.append("\"mode\":\"1\",\"appMarket\":\"GuanWang\",\"clientType\":\"").append(CLIENT).append("\",");
        body.append("\"woolUser\":\"false\",\"apkSignKey\":\"").append(APK_SIGN_KEY).append("\",");
        body.append("\"androidVersion\":\"13\",\"movieId\":\"").append(movieId).append("\",");
        body.append("\"episodeId\":\"").append(episodeId).append("\",");
        if (languageId != null) body.append("\"languageId\":\"").append(languageId).append("\",");
        body.append("\"isNewUser\":\"true\",\"resolution\":\"").append(resolution).append("\",");
        body.append("\"packageName\":\"").append(PKG).append("\"}");
        Map<String, String> headers = new LinkedHashMap<>(API_HEADERS);
        headers.put("Content-Type", "application/json");
        JsonNode root = decodeApi(responseText(http.send(new ProviderHttp.Request(
                "POST", url, headers, body.toString(), API_TIMEOUT, 3_000_000))), secKey);
        return root == null ? null : dataBlock(root);
    }

    private List<StreamSource> sourcesForEpisode(String secKey, String movieId, JsonNode episode) {
        String episodeId = text(episode, "id");
        if (episodeId.isBlank()) return List.of();

        List<Track> tracks = new ArrayList<>();
        JsonNode trackArray = episode.path("tracks");
        if (trackArray.isArray()) {
            for (JsonNode track : trackArray) {
                if (!track.path("existIndividualVideo").asBoolean()) continue;
                String languageId = text(track, "languageId");
                if (languageId.isBlank()) continue;
                tracks.add(new Track(languageId, text(track, "languageName"),
                        track.path("order").asInt(0)));
            }
        }
        tracks.sort(Comparator.comparingInt((Track track) -> languageRank(track.languageName()))
                .thenComparingInt(Track::order));
        for (Track track : tracks) {
            List<StreamSource> sources = new ArrayList<>();
            for (String resolution : List.of("2", "1")) {
                addVideo(sources, getVideo(secKey, movieId, episodeId, track.languageId(), resolution), resolution);
            }
            if (!sources.isEmpty()) return sortedUnique(sources);
        }
        List<StreamSource> shared = new ArrayList<>();
        for (String resolution : List.of("2", "1")) {
            addVideo(shared, getVideo(secKey, movieId, episodeId, null, resolution), resolution);
        }
        return sortedUnique(shared);
    }

    private static void addVideo(List<StreamSource> out, JsonNode data, String requestedResolution) {
        if (data == null) return;
        if (data.path("permissionDenied").asBoolean() || data.path("isPreview").asBoolean()) return;
        String url = text(data, "videoUrl").trim();
        if (!isHttpUrl(url) || url.toLowerCase(Locale.ROOT).matches(".*/(?:01_)?erotic/.*")) return;
        String quality = qualityFromUrl(url);
        if (quality == null) quality = "2".equals(requestedResolution) ? "720p" : "480p";
        out.add(new StreamSource(quality, url, PLAYBACK_HEADERS, "hls"));
    }

    private static String qualityFromUrl(String url) {
        Matcher matcher = URL_QUALITY.matcher(url);
        if (!matcher.find()) return null;
        try {
            int height = Integer.parseInt(matcher.group(1));
            return height >= 2160 ? "2160p" : height + "p";
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static List<StreamSource> sortedUnique(List<StreamSource> sources) {
        LinkedHashMap<String, StreamSource> unique = new LinkedHashMap<>();
        for (StreamSource source : sources) {
            unique.putIfAbsent(source.url() + "\n" + source.headers(), source);
        }
        List<StreamSource> result = new ArrayList<>(unique.values());
        result.sort(Comparator.comparingInt(source -> StreamSourceUtils.qualityHeight(source.quality())));
        return result;
    }

    private static int languageRank(String language) {
        String value = language == null ? "" : language.trim().toLowerCase(Locale.ROOT);
        if (value.equals("english") || value.equals("ost") || value.equals("original")
                || value.startsWith("original")) return 0;
        return 1;
    }

    // --- decrypt and parse -----------------------------------------------------

    private static String responseText(ProviderHttp.Response response) {
        if (!response.ok()) throw new ProviderHttp.ProviderHttpException("status " + response.status());
        return response.text();
    }

    private JsonNode decodeApi(String responseText, String secKey) {
        String cipher = extractCipher(responseText);
        String plain = decryptCastle(cipher, secKey);
        return MAPPER.readTree(plain);
    }

    static String extractCipher(String responseText) {
        String trimmed = responseText == null ? "" : responseText.trim();
        if (trimmed.isEmpty()) throw new ProviderHttp.ProviderHttpException("empty response");
        if (trimmed.startsWith("{")) {
            try {
                JsonNode parsed = MAPPER.readTree(trimmed);
                if (parsed != null && parsed.path("data").isString()) {
                    return parsed.path("data").asString("").trim();
                }
            } catch (Exception ignored) {
                // not JSON after all; the body is the ciphertext
            }
        }
        return trimmed;
    }

    static String decryptCastle(String cipherText, String secKey) {
        try {
            byte[] cipher = Base64.getDecoder().decode(cipherText.trim());
            if (cipher.length > 16 && cipher[0] == 'S' && cipher[1] == 'a' && cipher[2] == 'l'
                    && cipher[3] == 't' && cipher[4] == 'e' && cipher[5] == 'd' && cipher[6] == '_'
                    && cipher[7] == '_') {
                cipher = java.util.Arrays.copyOfRange(cipher, 16, cipher.length);
            }
            byte[] keyMaterial = Base64.getDecoder().decode(secKey.trim());
            byte[] salt = SECRET_SALT.getBytes(StandardCharsets.UTF_8);
            byte[] keyIv = new byte[16];
            int copied = 0;
            for (byte b : keyMaterial) {
                if (copied == 16) break;
                keyIv[copied++] = b;
            }
            for (byte b : salt) {
                if (copied == 16) break;
                keyIv[copied++] = b;
            }
            Cipher aes = Cipher.getInstance("AES/CBC/PKCS5Padding");
            aes.init(Cipher.DECRYPT_MODE, new SecretKeySpec(keyIv, "AES"), new IvParameterSpec(keyIv));
            String plain = new String(aes.doFinal(cipher), StandardCharsets.UTF_8);
            return LARGE_ID.matcher(plain).replaceAll(":\"$1\"");
        } catch (Exception e) {
            throw new ProviderHttp.ProviderHttpException("castle decrypt failed");
        }
    }

    private static JsonNode dataBlock(JsonNode node) {
        if (node != null && node.path("data").isObject()) return node.get("data");
        return node;
    }

    // --- data records and helpers ---------------------------------------------

    private record TmdbInfo(String title, int year, String originalLanguage, boolean isAnime,
                            List<TmdbSeasonSummary> seasons) {}

    private record Track(String languageId, String languageName, int order) {}

    private static Map<String, String> playbackHeaders() {
        LinkedHashMap<String, String> headers = new LinkedHashMap<>();
        headers.put("User-Agent", USER_AGENT);
        headers.put("Accept", "video/webm,video/ogg,video/*;q=0.9,application/ogg;q=0.7,audio/*;q=0.6,*/*;q=0.5");
        headers.put("Accept-Language", "en-US,en;q=0.9");
        headers.put("Sec-Fetch-Dest", "video");
        headers.put("Sec-Fetch-Mode", "no-cors");
        headers.put("Sec-Fetch-Site", "cross-site");
        headers.put("DNT", "1");
        return Map.copyOf(headers);
    }

    private static int yearOf(String date) {
        if (date == null || date.length() < 4) return 0;
        try {
            return Integer.parseInt(date.substring(0, 4));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) if (value != null && !value.isBlank()) return value;
        return "";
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

    private static String text(JsonNode node, String field) {
        if (node == null) return "";
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return "";
        if (value.isString()) return value.asString("");
        if (value.isNumber()) return value.toString();
        return "";
    }
}
