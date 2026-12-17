package com.tvpirate.backend.stream;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.tvpirate.backend.stream.RivestreamProvider.CandidateTargets;
import com.tvpirate.backend.stream.RivestreamProvider.ParsedQuality;
import com.tvpirate.backend.stream.RivestreamProvider.Target;
import com.tvpirate.backend.stream.StreamProvider.ResolveRequest;
import com.tvpirate.backend.stream.StreamProvider.StreamSource;

/** RiveStream cors unwrapping, live-probe rules and result ordering, all from fixtures. */
class RivestreamProviderTest {

    private static final byte[] FMP4 = concat(new byte[] {0, 0, 0, 0x18},
            "ftypisom".getBytes(StandardCharsets.UTF_8));
    private static final byte[] TS = concat(new byte[] {0x47, 0x40, 0x00, 0x10, 0x47, 0x41, 0x00, 0x11},
            new byte[] {0x47, 0x42, 0x00, 0x12});
    private static final byte[] PNG = {(byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a};

    @Test
    void corsUrlUnwrapsTheDirectTargetWithDecodedHeadersAndKeepsTheProxyAsFallback() {
        String inner = "https://api.vidbolt.cymru/p/abc/d/04/movies/50/550/v/4k/master.m3u8";
        String innerHeaders = "{\"User-Agent\":\"Custom UA\",\"Origin\":\"https://vidbolt.st\","
                + "\"Referer\":\"https://vidbolt.st/\"}";
        String raw = "https://cors.corsflix.net/m3u8?url=" + encode(inner)
                + "&headers=" + encode(innerHeaders);

        CandidateTargets targets = RivestreamProvider.buildCandidateTargets(raw, Map.of());

        assertThat(targets).isNotNull();
        assertThat(targets.primary().url()).isEqualTo(inner);
        assertThat(targets.primary().proxied()).isFalse();
        assertThat(targets.primary().headers())
                .containsEntry("User-Agent", "Custom UA")
                .containsEntry("Origin", "https://vidbolt.st")
                .containsEntry("Referer", "https://vidbolt.st/");
        assertThat(targets.fallback()).isNotNull();
        assertThat(targets.fallback().url()).isEqualTo(raw);
        assertThat(targets.fallback().proxied()).isTrue();
        assertThat(targets.fallback().headers())
                .containsEntry("Origin", "https://www.rivestream.app")
                .containsEntry("Referer", "https://www.rivestream.app/");
        assertThat(targets.fallback().headers().get("User-Agent")).contains("Chrome/131.0.0.0");
    }

    @Test
    void anInnerMinochinosHostUsesTheCorsProxyAsPrimaryAndHasNoFallback() {
        String inner = "https://x.minochinos.com/master.m3u8";
        String raw = "https://cors.corsflix.net/m3u8?url=" + encode(inner);

        CandidateTargets targets = RivestreamProvider.buildCandidateTargets(raw, Map.of());

        assertThat(targets).isNotNull();
        assertThat(targets.primary().url()).isEqualTo(raw);
        assertThat(targets.primary().proxied()).isTrue();
        assertThat(targets.fallback()).isNull();
    }

    @Test
    void missingDirectUrlFallsBackToTheProxyAndNonCorsUrlsKeepExplicitHeaders() {
        CandidateTargets proxyOnly = RivestreamProvider.buildCandidateTargets(
                "https://cors.corsflix.net/m3u8?foo=bar", Map.of());
        assertThat(proxyOnly.primary().url()).isEqualTo("https://cors.corsflix.net/m3u8?foo=bar");
        assertThat(proxyOnly.fallback()).isNull();

        CandidateTargets direct = RivestreamProvider.buildCandidateTargets(
                "https://media.example/master.m3u8", Map.of("Referer", "https://ref.example/"));
        assertThat(direct.primary().url()).isEqualTo("https://media.example/master.m3u8");
        assertThat(direct.primary().headers()).containsEntry("Referer", "https://ref.example/");
        assertThat(direct.primary().headers().get("User-Agent")).contains("Chrome/131.0.0.0");
        assertThat(direct.fallback()).isNull();
    }

    @Test
    void qualityAndLanguageParsingNormalisesToTheFrontendVocabulary() {
        assertThat(RivestreamProvider.parseQualityAndLanguage("4K", "en"))
                .isEqualTo(new ParsedQuality("2160p", "en"));
        assertThat(RivestreamProvider.parseQualityAndLanguage("HLS", "en"))
                .isEqualTo(new ParsedQuality("auto", "en"));
        assertThat(RivestreamProvider.parseQualityAndLanguage("Auto", "en"))
                .isEqualTo(new ParsedQuality("auto", "en"));
        assertThat(RivestreamProvider.parseQualityAndLanguage("1080p | Hindi", "en"))
                .isEqualTo(new ParsedQuality("1080p", "hi"));
        assertThat(RivestreamProvider.parseQualityAndLanguage("720p | English", "hi"))
                .isEqualTo(new ParsedQuality("720p", "en"));
        assertThat(RivestreamProvider.parseQualityAndLanguage("3840x1600", "en"))
                .isEqualTo(new ParsedQuality("1600p", "en"));
        assertThat(RivestreamProvider.parseQualityAndLanguage("720p", "ja"))
                .isEqualTo(new ParsedQuality("720p", "ja"));
        assertThat(RivestreamProvider.parseQualityAndLanguage("Hindi", "en"))
                .isEqualTo(new ParsedQuality("auto", "hi"));
    }

    @Test
    void mp4ProbeRejectsLiteralPngHtmlAndJsonButAcceptsFmp4UnderAnImageContentType() {
        assertThat(probeMp4(FakeProviderHttp.bytes(206, PNG, "image/jpeg"))).isFalse();
        assertThat(probeMp4(FakeProviderHttp.bytes(206,
                "<!DOCTYPE html><html>bad</html>".getBytes(StandardCharsets.UTF_8),
                "application/octet-stream"))).isFalse();
        assertThat(probeMp4(FakeProviderHttp.bytes(200,
                "{\"error\":\"not found\"}".getBytes(StandardCharsets.UTF_8),
                "application/json"))).isFalse();
        assertThat(probeMp4(FakeProviderHttp.bytes(206, FMP4, "image/jpeg"))).isTrue();
        assertThat(probeMp4(FakeProviderHttp.bytes(404, FMP4, "image/jpeg"))).isFalse();

        FakeProviderHttp http = new FakeProviderHttp(request -> FakeProviderHttp.bytes(206, FMP4, "image/jpeg"));
        RivestreamProvider provider = provider(http, new TestTmdbClient());
        provider.probeTargetPlayable(new Target("https://cdn.example/v.mp4", Map.of(), false), true);
        assertThat(http.requests().get(0).headers())
                .containsEntry("Range", "bytes=0-63")
                .containsEntry("Accept-Encoding", "identity");
    }

    @Test
    void hlsProbeWalksMasterVariantAndFirstSegmentAndRejectsFakePngOrHtmlBytes() {
        assertThat(probeHls(TS, "image/jpeg")).isTrue();
        assertThat(probeHls(FMP4, "image/png")).isTrue();
        assertThat(probeHls(PNG, "image/png")).isFalse();
        assertThat(probeHls("<!DOCTYPE html>".getBytes(StandardCharsets.UTF_8), "image/jpeg")).isFalse();
        assertThat(probeHls("{\"error\":\"access denied\"}".getBytes(StandardCharsets.UTF_8),
                "image/jpeg")).isFalse();

        FakeProviderHttp notPlaylist = new FakeProviderHttp(
                request -> FakeProviderHttp.textAt(200, "not a playlist", request.url()));
        RivestreamProvider provider = provider(notPlaylist, new TestTmdbClient());
        assertThat(provider.probeTargetPlayable(
                new Target("https://media.example/master.m3u8", Map.of(), false), false)).isFalse();
    }

    @Test
    void directTargetIsPreferredWhenItValidates() {
        String direct = "https://media.example/master.m3u8";
        String raw = corsUrl(direct);
        FakeProviderHttp http = scrapperServingElectra(
                "[{\"url\":\"" + raw + "\",\"quality\":\"1080p | English\",\"source\":\"Electra\",\"format\":\"hls\"}]",
                "hlsMasterWithAbsoluteSegment");

        List<StreamSource> sources = provider(http, tmdbMovie("en")).resolve(movie(550));

        assertThat(sources).singleElement().satisfies(source -> {
            assertThat(source.url()).isEqualTo(direct);
            assertThat(source.quality()).isEqualTo("1080p");
            assertThat(source.format()).isEqualTo("hls");
        });
        assertThat(http.requests()).noneMatch(request -> request.url().startsWith("https://cors.corsflix.net/"));
    }

    @Test
    void corsFallbackIsUsedWhenTheDirectTargetDoesNotValidate() {
        String direct = "https://media.example/master.m3u8";
        String raw = corsUrl(direct);
        String master = "#EXTM3U\n#EXTINF:4,\nhttps://media.example/seg.ts\n";
        FakeProviderHttp http = new FakeProviderHttp(request -> {
            if (request.url().startsWith("https://scrapper.rivestream.app/api/provider")) {
                if (request.url().contains("provider=electra")) {
                    return FakeProviderHttp.text(200, apiBody(
                            "[{\"url\":\"" + raw + "\",\"quality\":\"720p\",\"source\":\"Electra\",\"format\":\"hls\"}]"));
                }
                return FakeProviderHttp.text(200, apiBody("[]"));
            }
            if (request.url().equals(direct)) return FakeProviderHttp.text(404, "missing");
            if (request.url().equals(raw)) {
                return FakeProviderHttp.textAt(200, master, raw);
            }
            if (request.url().equals("https://media.example/seg.ts")) {
                return FakeProviderHttp.bytesAt(206, TS, "image/jpeg", request.url());
            }
            return null;
        });

        List<StreamSource> sources = provider(http, tmdbMovie("en")).resolve(movie(550));

        assertThat(sources).singleElement()
                .satisfies(source -> assertThat(source.url()).isEqualTo(raw));
        assertThat(http.requests()).anyMatch(request -> request.url().equals(direct));
        assertThat(http.requests()).anyMatch(request -> request.url().equals(raw));
    }

    @Test
    void resolveDedupesAndSortsAscendingByHeightAndKeepsOnlyPreferredAudio() {
        String sourcesJson = """
                [
                  {"url":"https://media.example/4k.mp4","quality":"4K | English","source":"Electra","format":"mp4"},
                  {"url":"https://media.example/1080.mp4","quality":"1080p | English","source":"Electra","format":"mp4"},
                  {"url":"https://media.example/1080-alt.mp4","quality":"1080p | English","source":"Electra","format":"mp4"},
                  {"url":"https://media.example/720.mp4","quality":"720p | English","source":"Electra","format":"mp4"},
                  {"url":"https://media.example/720.mp4","quality":"720p | English","source":"Electra","format":"mp4"},
                  {"url":"https://media.example/hindi.mp4","quality":"1080p | Hindi","source":"Electra","format":"mp4"},
                  {"url":"https://media.example/mkv.mkv","quality":"1080p | English","source":"Electra","format":"mkv"}
                ]
                """;
        FakeProviderHttp http = scrapperServingElectra(sourcesJson, "mp4Fmp4");
        List<StreamSource> result = provider(http, tmdbMovie("en")).resolve(movie(550));

        assertThat(result).extracting(StreamSource::quality)
                .containsExactly("720p", "1080p", "2160p");
        assertThat(result).extracting(StreamSource::url).containsExactly(
                "https://media.example/720.mp4",
                "https://media.example/1080.mp4",
                "https://media.example/4k.mp4");
        assertThat(result).allSatisfy(source -> {
            assertThat(source.format()).isEqualTo("mp4");
            assertThat(source.headers()).containsKey("User-Agent");
        });
        assertThat(http.requests()).noneMatch(request -> request.url().contains("hindi"));
        assertThat(http.requests()).noneMatch(request -> request.url().contains(".mkv"));
    }

    @Test
    void noUpstreamCandidatesYieldsAnEmptyList() {
        FakeProviderHttp http = new FakeProviderHttp(request -> FakeProviderHttp.text(200, apiBody("[]")));

        assertThat(provider(http, tmdbMovie("en")).resolve(movie(550))).isEmpty();
    }

    // --- helpers -------------------------------------------------------------

    private static boolean probeMp4(FakeProviderHttp.Response response) {
        FakeProviderHttp http = new FakeProviderHttp(request -> response);
        RivestreamProvider provider = provider(http, new TestTmdbClient());
        return provider.probeTargetPlayable(
                new Target("https://cdn.example/v.mp4", Map.of(), false), true);
    }

    private static boolean probeHls(byte[] segmentBytes, String contentType) {
        String master = "#EXTM3U\n#EXT-X-STREAM-INF:RESOLUTION=1920x1080\nvariant.m3u8\n";
        String variant = "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:4,\nseg.jpg\n";
        FakeProviderHttp http = new FakeProviderHttp(request -> {
            if (request.url().equals("https://media.example/master.m3u8")) {
                return FakeProviderHttp.textAt(200, master, request.url());
            }
            if (request.url().equals("https://media.example/variant.m3u8")) {
                return FakeProviderHttp.textAt(200, variant, request.url());
            }
            if (request.url().equals("https://media.example/seg.jpg")) {
                return FakeProviderHttp.bytesAt(206, segmentBytes, contentType, request.url());
            }
            return null;
        });
        RivestreamProvider provider = provider(http, new TestTmdbClient());
        return provider.probeTargetPlayable(
                new Target("https://media.example/master.m3u8", Map.of(), false), false);
    }

    private static RivestreamProvider provider(FakeProviderHttp http, TestTmdbClient tmdb) {
        return new RivestreamProvider(http, tmdb);
    }

    private static TestTmdbClient tmdbMovie(String language) {
        TestTmdbClient tmdb = new TestTmdbClient();
        tmdb.movie = TestTmdbClient.movie(550, "Fight Club", "Fight Club", language, "1999-10-15");
        return tmdb;
    }

    private static FakeProviderHttp scrapperServingElectra(String sourcesJson, String mediaMode) {
        return new FakeProviderHttp(request -> {
            if (request.url().startsWith("https://scrapper.rivestream.app/api/provider")) {
                if (request.url().contains("provider=electra")) {
                    return FakeProviderHttp.text(200, apiBody(sourcesJson));
                }
                return FakeProviderHttp.text(200, apiBody("[]"));
            }
            if ("mp4Fmp4".equals(mediaMode) && request.url().endsWith(".mp4")) {
                return FakeProviderHttp.bytesAt(206, FMP4, "image/jpeg", request.url());
            }
            if ("hlsMasterWithAbsoluteSegment".equals(mediaMode)
                    && request.url().equals("https://media.example/master.m3u8")) {
                return FakeProviderHttp.textAt(200,
                        "#EXTM3U\n#EXTINF:4,\nhttps://media.example/seg.ts\n", request.url());
            }
            if ("hlsMasterWithAbsoluteSegment".equals(mediaMode)
                    && request.url().equals("https://media.example/seg.ts")) {
                return FakeProviderHttp.bytesAt(206, TS, "image/jpeg", request.url());
            }
            return null;
        });
    }

    private static String apiBody(String sourcesJson) {
        return "{\"data\":{\"sources\":" + sourcesJson + "}}";
    }

    private static String corsUrl(String inner) {
        return "https://cors.corsflix.net/m3u8?url=" + encode(inner);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] out = new byte[first.length + second.length];
        System.arraycopy(first, 0, out, 0, first.length);
        System.arraycopy(second, 0, out, first.length, second.length);
        return out;
    }

    private static ResolveRequest movie(long tmdbId) {
        return new ResolveRequest("movie", tmdbId, null, null);
    }
}
