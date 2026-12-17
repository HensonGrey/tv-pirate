package com.tvpirate.backend.stream;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.Test;

import com.tvpirate.backend.stream.StreamProvider.ResolveRequest;
import com.tvpirate.backend.stream.StreamProvider.StreamSource;
import com.tvpirate.backend.tmdb.TmdbClient.TmdbSeasonSummary;

/** Castle's AES-CBC wire, row matching, season routing, audio track choice and quality mapping. */
class CastleProviderTest {

    private static final String SEC_KEY = Base64.getEncoder().encodeToString("secret".getBytes(StandardCharsets.UTF_8));
    private static final String SALT = "T!BgJB";
    private static final String US_MOVIE_ID = "7269776931136512";
    private static final String WRONG_MOVIE_ID = "7292504997497856";
    private static final String EPISODE_ID = "7269776949388288";

    @Test
    void aMovieIsMatchedByTitleAndYearThenItsSharedVideoBecomesTwoRealQualities() {
        TestTmdbClient tmdb = new TestTmdbClient();
        tmdb.movie = TestTmdbClient.movie(550, "Fight Club", "Fight Club", "en", "1999-10-15");
        FakeProviderHttp http = new FakeProviderHttp(request -> {
            String url = request.url();
            if (url.contains("getSecurityKey")) {
                return FakeProviderHttp.text(200, "{\"code\":200,\"data\":\"" + SEC_KEY + "\"}");
            }
            if (url.contains("searchByKeyword")) {
                assertThat(url).contains("keyword=Fight+Club");
                return FakeProviderHttp.text(200, wrap(searchRows()));
            }
            if (url.contains("/film-api/v1.9.9/movie")) {
                assertThat(url).contains("movieId=" + US_MOVIE_ID);
                return FakeProviderHttp.text(200, encrypt(movieDetails()));
            }
            if (url.contains("getVideo2")) {
                assertThat(request.method()).isEqualTo("POST");
                if (request.body().contains("\"resolution\":\"2\"")) {
                    return FakeProviderHttp.text(200, wrap(video("https://img1.hscow.com/hls/78164859/720/index_287.m3u8?Expires=1&Signature=x")));
                }
                return FakeProviderHttp.text(200, wrap(video("https://img1.hscow.com/hls_mps/78164859/480/index_287.m3u8?Expires=1&Signature=y")));
            }
            return FakeProviderHttp.text(500, "unexpected " + url);
        });

        List<StreamSource> sources = new CastleProvider(http, tmdb).resolve(movie(550));

        assertThat(sources).extracting(StreamSource::quality).containsExactly("480p", "720p");
        assertThat(sources.get(1).url()).contains("/hls/78164859/720/index_287.m3u8");
        assertThat(sources.get(0).url()).contains("/hls_mps/78164859/480/index_287.m3u8");
        assertThat(sources).allSatisfy(source -> {
            assertThat(source.format()).isEqualTo("hls");
            assertThat(source.headers()).containsEntry("Sec-Fetch-Dest", "video")
                    .containsEntry("DNT", "1")
                    .containsKey("User-Agent");
            assertThat(source.headers().get("User-Agent")).contains("Chrome/137.0.0.0");
        });
        assertThat(http.count("movieId=" + WRONG_MOVIE_ID)).isZero();
    }

    @Test
    void aSeriesSeasonRoutesThroughTheSeasonSpecificMovieId() {
        TestTmdbClient tmdb = new TestTmdbClient();
        tmdb.tv = TestTmdbClient.tv(1396, "Breaking Bad", "Breaking Bad", "en", "2008-01-20",
                List.of(TestTmdbClient.seasonSummary(1, 7)));
        FakeProviderHttp http = new FakeProviderHttp(request -> {
            String url = request.url();
            if (url.contains("getSecurityKey")) {
                return FakeProviderHttp.text(200, "{\"code\":200,\"data\":\"" + SEC_KEY + "\"}");
            }
            if (url.contains("searchByKeyword")) {
                return FakeProviderHttp.text(200, wrap(searchRows("Breaking Bad", "1397000000000001", 1, "TV Shows")));
            }
            if (url.contains("/film-api/v1.9.9/movie")) {
                if (url.contains("movieId=1397000000000001")) {
                    return FakeProviderHttp.text(200, encrypt(
                            "{\"code\":200,\"data\":{\"seasons\":[{\"number\":1,\"movieId\":\"2299000000000002\"}]}}"));
                }
                if (url.contains("movieId=2299000000000002")) {
                    return FakeProviderHttp.text(200, encrypt(movieDetails()));
                }
                return FakeProviderHttp.text(500, "wrong details id");
            }
            if (url.contains("getVideo2")) {
                if (request.body().contains("\"resolution\":\"2\"")) {
                    return FakeProviderHttp.text(200, wrap(video("https://img1.hscow.com/hls/78164859/720/index_287.m3u8?a=1")));
                }
                return FakeProviderHttp.text(200, wrap(video("https://img1.hscow.com/hls_mps/78164859/480/index_287.m3u8?a=2")));
            }
            return FakeProviderHttp.text(500, "unexpected " + url);
        });

        List<StreamSource> sources = new CastleProvider(http, tmdb)
                .resolve(new ResolveRequest("tv", 1396L, 1, 1));

        assertThat(sources).hasSize(2);
        assertThat(http.count("movieId=2299000000000002")).isGreaterThanOrEqualTo(1);
    }

    @Test
    void aRequestedSeasonThatDoesNotExistReturnsEmpty() {
        TestTmdbClient tmdb = new TestTmdbClient();
        tmdb.tv = TestTmdbClient.tv(1396, "Breaking Bad", "Breaking Bad", "en", "2008-01-20",
                List.of(TestTmdbClient.seasonSummary(1, 7)));
        FakeProviderHttp http = castleHttp("""
                {"code":200,"data":{"seasons":[{"number":1,"movieId":"2299000000000002"}]}}
                """, null);

        assertThat(new CastleProvider(http, tmdb).resolve(new ResolveRequest("tv", 1396L, 2, 1)))
                .isEmpty();
    }

    @Test
    void anIndividualEnglishTrackIsChosenBeforeOtherDubs() {
        TestTmdbClient tmdb = new TestTmdbClient();
        tmdb.movie = TestTmdbClient.movie(550, "Fight Club", "Fight Club", "en", "1999-10-15");
        String details = """
                {"code":200,"data":{"episodes":[{"id":7269776949388288,"number":1,"tracks":[
                  {"languageId":1004,"languageName":"Hindi","existIndividualVideo":true,"order":2},
                  {"languageId":1003,"languageName":"English","existIndividualVideo":true,"order":1}
                ]}]}}
                """;
        FakeProviderHttp http = new FakeProviderHttp(request -> {
            String url = request.url();
            if (url.contains("getSecurityKey")) {
                return FakeProviderHttp.text(200, "{\"code\":200,\"data\":\"" + SEC_KEY + "\"}");
            }
            if (url.contains("searchByKeyword")) return FakeProviderHttp.text(200, wrap(searchRows()));
            if (url.contains("/film-api/v1.9.9/movie")) return FakeProviderHttp.text(200, encrypt(details));
            if (url.contains("getVideo2")) {
                assertThat(request.body()).contains("\"languageId\":\"1003\"");
                assertThat(request.body()).doesNotContain("\"languageId\":\"1004\"");
                boolean hd = request.body().contains("\"resolution\":\"2\"");
                return FakeProviderHttp.text(200, wrap(video(hd
                        ? "https://img1.hscow.com/hls/78164859/720/english.m3u8"
                        : "https://img1.hscow.com/hls_mps/78164859/480/english.m3u8")));
            }
            return FakeProviderHttp.text(500, "unexpected " + url);
        });

        List<StreamSource> sources = new CastleProvider(http, tmdb).resolve(movie(550));

        assertThat(sources).extracting(StreamSource::quality).containsExactly("480p", "720p");
        assertThat(sources).allSatisfy(source -> assertThat(source.url()).contains("english"));
    }

    @Test
    void aDeniedResolutionIsSkippedAndAPreviewIsNeverReturned() {
        TestTmdbClient tmdb = new TestTmdbClient();
        tmdb.movie = TestTmdbClient.movie(550, "Fight Club", "Fight Club", "en", "1999-10-15");
        FakeProviderHttp http = new FakeProviderHttp(request -> {
            String url = request.url();
            if (url.contains("getSecurityKey")) return FakeProviderHttp.text(200, "{\"code\":200,\"data\":\"" + SEC_KEY + "\"}");
            if (url.contains("searchByKeyword")) return FakeProviderHttp.text(200, wrap(searchRows()));
            if (url.contains("/film-api/v1.9.9/movie")) return FakeProviderHttp.text(200, encrypt(movieDetails()));
            if (url.contains("getVideo2")) {
                boolean hd = request.body().contains("\"resolution\":\"2\"");
                String data = hd
                        ? "{\"code\":200,\"data\":{\"permissionDenied\":true}}"
                        : "{\"code\":200,\"data\":{\"isPreview\":true,\"videoUrl\":\"https://img1.hscow.com/hls_mps/78164859/480/preview.m3u8\"}}";
                return FakeProviderHttp.text(200, wrap(data));
            }
            return FakeProviderHttp.text(500, "unexpected " + url);
        });

        assertThat(new CastleProvider(http, tmdb).resolve(movie(550))).isEmpty();
    }

    @Test
    void noConfidentMatchMeansNoSourcesEvenWhenSearchReturnedRows() {
        TestTmdbClient tmdb = new TestTmdbClient();
        tmdb.movie = TestTmdbClient.movie(550, "A Completely Different Film", "A Completely Different Film", "en", "1999-10-15");
        FakeProviderHttp http = new FakeProviderHttp(request -> {
            if (request.url().contains("getSecurityKey")) return FakeProviderHttp.text(200, "{\"code\":200,\"data\":\"" + SEC_KEY + "\"}");
            if (request.url().contains("searchByKeyword")) return FakeProviderHttp.text(200, wrap(searchRows()));
            return FakeProviderHttp.text(500, "details must not be called");
        });

        assertThat(new CastleProvider(http, tmdb).resolve(movie(550))).isEmpty();
        assertThat(http.count("/film-api/v1.9.9/movie")).isZero();
    }

    @Test
    void aGarbledEncryptedResponseMeansNoSourcesInsteadOfA500() {
        TestTmdbClient tmdb = new TestTmdbClient();
        tmdb.movie = TestTmdbClient.movie(550, "Fight Club", "Fight Club", "en", "1999-10-15");
        FakeProviderHttp http = new FakeProviderHttp(request -> {
            if (request.url().contains("getSecurityKey")) return FakeProviderHttp.text(200, "{\"code\":200,\"data\":\"" + SEC_KEY + "\"}");
            if (request.url().contains("searchByKeyword")) return FakeProviderHttp.text(200, "not base64 at all !!!");
            return FakeProviderHttp.text(500, "unreachable");
        });

        assertThat(new CastleProvider(http, tmdb).resolve(movie(550))).isEmpty();
    }

    @Test
    void theCiphertextExtractorAcceptsBothJsonWrappersAndRawBodies() {
        assertThat(CastleProvider.extractCipher("{\"code\":200,\"data\":\"QUJD\"}")).isEqualTo("QUJD");
        assertThat(CastleProvider.extractCipher("  QUJD  ")).isEqualTo("QUJD");
    }

    @Test
    void decryptCastleRoundTripsJsonAndQuotesLargeNumericIds() {
        String plain = "{\"id\":7269776949388288,\"title\":\"x\"}";
        String cipher = encrypt(plain);

        String decrypted = CastleProvider.decryptCastle(cipher, SEC_KEY);

        assertThat(decrypted).contains("\"id\":\"7269776949388288\"");
        assertThat(decrypted).contains("\"title\":\"x\"");
    }

    // --- fixtures and helpers --------------------------------------------------

    private static FakeProviderHttp castleHttp(String detailsJson, String unused) {
        return new FakeProviderHttp(request -> {
            String url = request.url();
            if (url.contains("getSecurityKey")) return FakeProviderHttp.text(200, "{\"code\":200,\"data\":\"" + SEC_KEY + "\"}");
            if (url.contains("searchByKeyword")) {
                return FakeProviderHttp.text(200, wrap(searchRows("Breaking Bad", "1397000000000001", 1, "TV Shows")));
            }
            if (url.contains("/film-api/v1.9.9/movie")) return FakeProviderHttp.text(200, encrypt(detailsJson));
            return FakeProviderHttp.text(500, "unexpected " + url);
        });
    }

    /** An encrypted API answer wrapped in the JSON envelope used by the real service. */
    private static String wrap(String plain) {
        return "{\"code\":200,\"msg\":\"OK\",\"data\":\"" + encrypt(plain) + "\"}";
    }

    private static String searchRows() {
        return searchRows("Fight Club", US_MOVIE_ID, 2, "Movies");
    }

    private static String searchRows(String title, String correctId, int movieType, String typeName) {
        return "{\"code\":200,\"data\":{\"page\":1,\"rows\":["
                + "{\"id\":\"" + WRONG_MOVIE_ID + "\",\"title\":\"" + title
                + "\",\"movieType\":" + movieType + ",\"movieTypeName\":\"" + typeName
                + "\",\"publishTime\":" + ("Breaking Bad".equals(title) ? "631152000000" : "1702634400000")
                + ",\"tags\":[\"Action\"],\"languages\":[\"Hindi\"],"
                + "\"briefIntroduction\":\"A remake\"},"
                + "{\"id\":\"" + correctId + "\",\"title\":\"" + title
                + "\",\"movieType\":" + movieType + ",\"movieTypeName\":\"" + typeName
                + "\",\"publishTime\":" + ("Breaking Bad".equals(title) ? "1200787200000" : "939981600000")
                + ",\"tags\":[\"Drama\"],\"languages\":[\"English\"],\"briefIntroduction\":\"The original\"}]}}";
    }

    /** Episode id deliberately unquoted so the decrypt-time big-ID fix is exercised. */
    private static String movieDetails() {
        return "{\"code\":200,\"data\":{\"episodes\":[{\"id\":" + EPISODE_ID + ",\"number\":1,\"tracks\":["
                + "{\"languageId\":1003,\"languageName\":\"English\",\"isDefault\":true,"
                + "\"existIndividualVideo\":false,\"order\":1}]}]}}";
    }

    private static String video(String url) {
        return "{\"code\":200,\"data\":{\"videoUrl\":\"" + url + "\",\"permissionDenied\":false,\"isPreview\":false}}";
    }

    private static String encrypt(String plain) {
        try {
            byte[] keyIv = keyIv(SEC_KEY);
            Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(keyIv, "AES"), new IvParameterSpec(keyIv));
            return Base64.getEncoder().encodeToString(cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static byte[] keyIv(String secKey) {
        byte[] material = Base64.getDecoder().decode(secKey);
        byte[] salt = SALT.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[16];
        int copied = 0;
        for (byte b : material) {
            if (copied == 16) break;
            out[copied++] = b;
        }
        for (byte b : salt) {
            if (copied == 16) break;
            out[copied++] = b;
        }
        return out;
    }

    private static ResolveRequest movie(long tmdbId) {
        return new ResolveRequest("movie", tmdbId, null, null);
    }
}
