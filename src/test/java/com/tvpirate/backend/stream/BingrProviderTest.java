package com.tvpirate.backend.stream;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.tvpirate.backend.stream.StreamProvider.ResolveRequest;
import com.tvpirate.backend.stream.StreamProvider.StreamSource;

/** Bingr via its Vidly companion player: HTML -> signed HLS master URLs. */
class BingrProviderTest {

    private static final String MASTER = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS="avc1.640028"
            1080p/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=1280x720
            720p/index.m3u8
            """;

    @Test
    void moviePageMastersBecomePlayableSourcesWithTheVidlyHeaders() {
        FakeProviderHttp http = new FakeProviderHttp(request -> {
            if (request.url().equals("https://vidly.pro/movie/550")) {
                return FakeProviderHttp.text(200, "<html><script>\"u\":\"https://api.rousav.tech/p/x/master.m3u8?x=1&y=2\"</script></html>");
            }
            if (request.url().equals("https://api.rousav.tech/p/x/master.m3u8?x=1&y=2")) {
                return FakeProviderHttp.text(200, MASTER);
            }
            return FakeProviderHttp.text(404, "nope");
        });
        List<StreamSource> sources = new BingrProvider(http).resolve(movie(550));

        assertThat(sources).singleElement().satisfies(source -> {
            assertThat(source.quality()).isEqualTo("1080p");
            assertThat(source.url()).isEqualTo("https://api.rousav.tech/p/x/master.m3u8?x=1&y=2");
            assertThat(source.format()).isEqualTo("hls");
            assertThat(source.headers())
                    .containsEntry("Referer", "https://vidly.pro/")
                    .containsEntry("Origin", "https://vidly.pro")
                    .containsKey("User-Agent");
            assertThat(source.headers().get("User-Agent")).contains("Chrome/130.0.0.0");
        });
        FakeProviderHttp.Request page = http.requestMatching("vidly.pro/movie/550");
        assertThat(page.headers()).containsEntry("Referer", "https://vidly.pro/");
    }

    @Test
    void tvPageUsesTheSeasonAndEpisodePath() {
        FakeProviderHttp http = new FakeProviderHttp(request -> {
            if (request.url().startsWith("https://vidly.pro/")) {
                return FakeProviderHttp.text(200, "https://cdn.example/tv/master.m3u8");
            }
            return FakeProviderHttp.text(200, MASTER);
        });

        new BingrProvider(http).resolve(new ResolveRequest("tv", 1396L, 1, 1));

        assertThat(http.requestMatching("vidly.pro/").url()).isEqualTo("https://vidly.pro/tv/1396/1/1");
    }

    @Test
    void duplicateAndHtmlEncodedUrlsAreDecodedAndDeduplicated() {
        FakeProviderHttp http = new FakeProviderHttp(request -> {
            if (request.url().startsWith("https://vidly.pro/")) {
                return FakeProviderHttp.text(200, """
                        <a href="https://cdn.example/a/master.m3u8?x=1&amp;y=2">a</a>
                        <b>https://cdn.example/a/master.m3u8?x=1&y=2</b>
                        """);
            }
            return FakeProviderHttp.text(200, MASTER);
        });

        List<StreamSource> sources = new BingrProvider(http).resolve(movie(550));

        assertThat(sources).hasSize(1);
        assertThat(sources.get(0).url()).isEqualTo("https://cdn.example/a/master.m3u8?x=1&y=2");
    }

    @Test
    void onlyUrlsThatActuallyAnswerWithAnHlsPlaylistAreReturned() {
        FakeProviderHttp http = new FakeProviderHttp(request -> {
            if (request.url().startsWith("https://vidly.pro/")) {
                return FakeProviderHttp.text(200, "https://cdn.example/broken/master.m3u8");
            }
            return FakeProviderHttp.text(200, "<html>not a playlist</html>");
        });

        assertThat(new BingrProvider(http).resolve(movie(550))).isEmpty();
    }

    @Test
    void anErrorPageOrAnEmptyPageMeansNoSources() {
        FakeProviderHttp error = new FakeProviderHttp(request -> FakeProviderHttp.text(403, "Just a moment"));
        assertThat(new BingrProvider(error).resolve(movie(550))).isEmpty();

        FakeProviderHttp empty = new FakeProviderHttp(request -> FakeProviderHttp.text(200, "<html></html>"));
        assertThat(new BingrProvider(empty).resolve(movie(550))).isEmpty();
    }

    @Test
    void theTallestAdvertisedResolutionBecomesTheQualityLabel() {
        assertThat(BingrProvider.qualityFromMaster("#EXTM3U\n#EXT-X-STREAM-INF:RESOLUTION=3840x2160\nv"))
                .isEqualTo("2160p");
        assertThat(BingrProvider.qualityFromMaster("#EXTM3U\n#EXT-X-STREAM-INF:RESOLUTION=1280x720\nv"))
                .isEqualTo("720p");
        assertThat(BingrProvider.qualityFromMaster("#EXTM3U\n#EXTINF:6,")).isEqualTo("auto");
    }

    private static ResolveRequest movie(long tmdbId) {
        return new ResolveRequest("movie", tmdbId, null, null);
    }
}
