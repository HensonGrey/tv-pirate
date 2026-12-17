package com.tvpirate.backend.stream;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.Test;

import com.tvpirate.backend.stream.StreamProvider.ResolveRequest;
import com.tvpirate.backend.stream.StreamProvider.StreamSource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** MoviesHubHD / VidNest: AES-GCM wire, row mapping, language preference and probe filtering. */
class MovieshubhdProviderTest {

    private static final String SECRET = "K3p8vQ2mX9rL5wZ0fN7bG1sH4tJ6dC9_y8S3wM1nQ5pL2";
    private static final String ALPHA = "RB0fpH8ZEyVLkv7c2i6MAJ5u3IKFDxlS1NTsnGaqmXYdUrtzjwObCgQP94hoeW+/";
    private static final Pattern NONCE = Pattern.compile("[?&]_n=([A-Za-z0-9]+)");
    private static final String MASTER = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=1920x1080\n"
            + "https://cdn.example/variant.m3u8\n";
    private static final String MEDIA = "#EXTM3U\n#EXTINF:6,\nseg.ts\n";

    @Test
    void aVidnestAnswerIsDecryptedMappedAndProbed() throws Exception {
        String payload = """
                {"streams":[{"url":"https://cdn.example/hindi/master.m3u8","language":"Hindi",
                 "quality":"1080p","type":"hls","headers":{"Referer":"https://ref.example/"}}],
                 "totalLanguages":1}
                """;
        FakeProviderHttp http = vidnestHttp(path -> path.contains("/allmovies/") ? payload : null);
        List<StreamSource> sources = new MovieshubhdProvider(http).resolve(movie(550));

        assertThat(sources).singleElement().satisfies(source -> {
            assertThat(source.quality()).isEqualTo("1080p");
            assertThat(source.url()).isEqualTo("https://cdn.example/hindi/master.m3u8");
            assertThat(source.format()).isEqualTo("hls");
            assertThat(source.headers())
                    .containsEntry("Referer", "https://ref.example/")
                    .containsKey("User-Agent");
            assertThat(source.headers().get("User-Agent")).contains("Chrome/126.0.0.0");
        });
        FakeProviderHttp.Request api = http.requestMatching("/allmovies/movie/550");
        assertThat(api.headers()).containsEntry("Referer", "https://vidnest.fun/")
                .containsEntry("Origin", "https://vidnest.fun");
        assertThat(http.requestMatching("cdn.example/hindi/master.m3u8").headers())
                .containsEntry("Range", "bytes=0-2047");
        assertThat(http.requestMatching("cdn.example/variant.m3u8").headers())
                .doesNotContainKey("Range");
    }

    @Test
    void tvUsesTheSeasonAndEpisodePath() {
        FakeProviderHttp http = vidnestHttp(path -> path.contains("/allmovies/tv/1396/1/2")
                ? "{\"streams\":[{\"url\":\"https://cdn.example/tv.m3u8\",\"type\":\"hls\"}]}" : null);

        assertThat(new MovieshubhdProvider(http).resolve(new ResolveRequest("tv", 1396L, 1, 2)))
                .hasSize(1);
        assertThat(http.count("/allmovies/tv/1396/1/2")).isEqualTo(1);
    }

    @Test
    void englishRowsComeBeforeDubsAndQualitySortsAscendingWithinALanguage() {
        String payload = """
                {"streams":[
                  {"url":"https://cdn.example/hindi.m3u8","language":"Hindi","quality":"720p","type":"hls"},
                  {"url":"https://cdn.example/english-720.m3u8","language":"English","quality":"720p","type":"hls"},
                  {"url":"https://cdn.example/english-auto.m3u8","language":"English","quality":"auto","type":"hls"}
                ]}
                """;
        FakeProviderHttp http = vidnestHttp(path -> path.contains("/allmovies/") ? payload : null);
        List<StreamSource> sources = new MovieshubhdProvider(http).resolve(movie(550));

        assertThat(sources).extracting(StreamSource::url).containsExactly(
                "https://cdn.example/english-720.m3u8",
                "https://cdn.example/english-auto.m3u8",
                "https://cdn.example/hindi.m3u8");
    }

    @Test
    void anHtmlErrorPageIsNotReturnedAsAPlayableSource() {
        String payload = "{\"streams\":[{\"url\":\"https://cdn.example/page\",\"type\":\"hls\"}]}";
        FakeProviderHttp http = vidnestHttp(path -> path.contains("/allmovies/") ? payload : null);
        FakeProviderHttp real = new FakeProviderHttp(request -> {
            if (request.url().contains("promox.vidnest.fun")) {
                return http.send(request);
            }
            return FakeProviderHttp.text(200, "<!doctype html><html>bad</html>");
        });

        assertThat(new MovieshubhdProvider(real).resolve(movie(550))).isEmpty();
    }

    @Test
    void anMkvFileIsRejectedEvenWhenTheProviderCallsItMp4() {
        String payload = "{\"streams\":[{\"url\":\"https://cdn.example/file.mkv\",\"type\":\"mp4\",\"language\":\"English\"}]}";
        FakeProviderHttp fake = vidnestHttp(path -> path.contains("/allmovies/") ? payload : null);
        FakeProviderHttp real = new FakeProviderHttp(request -> {
            if (request.url().contains("promox.vidnest.fun")) return fake.send(request);
            return FakeProviderHttp.bytes(206, new byte[]{0x1A, 0x45, (byte) 0xDF, (byte) 0xA3, 0, 0, 0, 0},
                    "application/octet-stream");
        });

        assertThat(new MovieshubhdProvider(real).resolve(movie(550))).isEmpty();
    }

    @Test
    void anAuthWalledProbeIsNotReturnedBecauseAnotherProviderShouldGetTheTurn() {
        String payload = "{\"streams\":[{\"url\":\"https://cdn.example/blocked.m3u8\",\"type\":\"hls\"}]}";
        FakeProviderHttp fake = vidnestHttp(path -> path.contains("/allmovies/") ? payload : null);
        FakeProviderHttp real = new FakeProviderHttp(request -> {
            if (request.url().contains("promox.vidnest.fun")) return fake.send(request);
            return FakeProviderHttp.text(403, "forbidden");
        });

        assertThat(new MovieshubhdProvider(real).resolve(movie(550))).isEmpty();
    }

    @Test
    void aDirectMp4WithMediaBytesIsAccepted() {
        String payload = "{\"url\":\"https://cdn.example/english.mp4\",\"type\":\"mp4\",\"quality\":\"720p\"}";
        FakeProviderHttp fake = vidnestHttp(path -> path.contains("/allmovies/") ? payload : null);
        FakeProviderHttp real = new FakeProviderHttp(request -> {
            if (request.url().contains("promox.vidnest.fun")) return fake.send(request);
            return FakeProviderHttp.bytes(206, new byte[]{0, 0, 0, 0x18, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'},
                    "video/mp4");
        });
        List<StreamSource> sources = new MovieshubhdProvider(real).resolve(movie(550));

        assertThat(sources).singleElement().satisfies(source -> {
            assertThat(source.format()).isEqualTo("mp4");
            assertThat(source.quality()).isEqualTo("720p");
        });
    }

    @Test
    void noProviderAnswerAtAllMeansNoSources() {
        FakeProviderHttp http = vidnestHttp(path -> null);
        assertThat(new MovieshubhdProvider(http).resolve(movie(550))).isEmpty();
    }

    @Test
    void decryptV2ReadsAGcmPayloadAndRejectsATamperedOne() throws Exception {
        String nonce = "abcDEF0123456789abcDE";
        String encrypted = encryptV2("{\"hello\":\"world\"}", nonce);
        JsonNode root = JsonMapper.builder().build().readTree(encrypted);

        JsonNode plain = MovieshubhdProvider.decryptV2(root.get("d").asString(), root.get("n").asString());
        assertThat(plain).isNotNull();
        assertThat(plain.get("hello").asString()).isEqualTo("world");

        String tampered = root.get("d").asString();
        char first = tampered.charAt(0);
        tampered = (first == 'A' ? 'B' : 'A') + tampered.substring(1);
        assertThat(MovieshubhdProvider.decryptV2(tampered, nonce)).isNull();
    }

    @Test
    void theLegacyAlphabetDecoderRoundTripsText() {
        String text = "{\"url\":\"https://example.test/x\",\"n\":42}";
        assertThat(MovieshubhdProvider.decodeAlphabetBase64(encodeAlphabet(text))).isEqualTo(text);
    }

    @Test
    void qualityFollowsTheProvidersOwnVocabulary() {
        assertThat(MovieshubhdProvider.qualityOf("4K https://x")).isEqualTo("2160p");
        assertThat(MovieshubhdProvider.qualityOf("720 https://x/video")).isEqualTo("720p");
        assertThat(MovieshubhdProvider.qualityOf("auto https://x/video")).isEqualTo("auto");
        assertThat(MovieshubhdProvider.qualityOf("1080p https://x")).isEqualTo("1080p");
    }

    /** A fake VidNest backend: the selected provider returns an encrypted payload, the rest 502, CDN probes pass. */
    private static FakeProviderHttp vidnestHttp(java.util.function.Function<String, String> payloadFor) {
        return new FakeProviderHttp(request -> {
            if (request.url().contains("promox.vidnest.fun")) {
                String payload = payloadFor.apply(request.url());
                if (payload == null) return FakeProviderHttp.text(502, "bad gateway");
                Matcher matcher = NONCE.matcher(request.url());
                String nonce = matcher.find() ? matcher.group(1) : "missing";
                try {
                    return FakeProviderHttp.text(200, encryptV2(payload, nonce));
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
            if (request.url().equals("https://cdn.example/variant.m3u8")) {
                return FakeProviderHttp.text(200, MEDIA);
            }
            if (request.url().endsWith(".m3u8")) {
                return FakeProviderHttp.text(200, request.url().contains("master") ? MASTER : MEDIA);
            }
            return FakeProviderHttp.text(404, "not found");
        });
    }

    private static String encryptV2(String payload, String nonce) throws Exception {
        byte[] iv = new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12};
        byte[] key = MessageDigest.getInstance("SHA-256")
                .digest((nonce + "|" + SECRET).getBytes(StandardCharsets.UTF_8));
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        byte[] sealed = cipher.doFinal(payload.getBytes(StandardCharsets.UTF_8));
        byte[] raw = new byte[iv.length + sealed.length];
        System.arraycopy(iv, 0, raw, 0, iv.length);
        System.arraycopy(sealed, 0, raw, iv.length, sealed.length);
        String d = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        return "{\"v\":2,\"n\":\"" + nonce + "\",\"d\":\"" + d + "\"}";
    }

    private static String encodeAlphabet(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder();
        int buffer = 0;
        int bits = 0;
        for (byte b : bytes) {
            buffer = (buffer << 8) | (b & 0xFF);
            bits += 8;
            while (bits >= 6) {
                bits -= 6;
                out.append(ALPHA.charAt((buffer >> bits) & 0x3F));
            }
        }
        if (bits > 0) out.append(ALPHA.charAt((buffer << (6 - bits)) & 0x3F));
        return out.toString();
    }

    private static ResolveRequest movie(long tmdbId) {
        return new ResolveRequest("movie", tmdbId, null, null);
    }
}
