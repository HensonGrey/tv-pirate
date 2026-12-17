package com.tvpirate.backend.stream;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.tvpirate.backend.stream.StreamProvider.ResolveRequest;
import com.tvpirate.backend.stream.StreamProvider.StreamSource;

/** Cinezo/Punkflix JSON-to-source mapping, from recorded wire shapes. */
class CinezoProviderTest {

    private static final String MOVIE_JSON = """
            {
              "title": "Fight Club",
              "year": 1999,
              "type": "Movie",
              "expires_in_sec": 14400,
              "quality": {"resolution": "3840x1600", "video_codec": "h264", "hdr": "SDR"},
              "stream": {
                "original": "https://media.punkflix.net/s/abc/index.m3u8?t=1797633000&s=deadbeef",
                "remux": "https://punkflix.net/a/1797539377/abc/file",
                "hls": "https://media.punkflix.net/s/abc/index.m3u8?t=1797633000&s=deadbeef"
              },
              "audio": [{}, {}, {}, {}],
              "subtitles": [{}, {}, {}]
            }
            """;

    @Test
    void movieRequestMapsTheSingleHlsMasterAndPlaybackHeaders() {
        FakeProviderHttp http = new FakeProviderHttp(request -> FakeProviderHttp.text(200, MOVIE_JSON));
        List<StreamSource> sources = new CinezoProvider(http).resolve(movie(550));

        assertThat(sources).singleElement().satisfies(source -> {
            assertThat(source.quality()).isEqualTo("1600p");
            assertThat(source.url()).isEqualTo(
                    "https://media.punkflix.net/s/abc/index.m3u8?t=1797633000&s=deadbeef");
            assertThat(source.format()).isEqualTo("hls");
            assertThat(source.headers())
                    .containsEntry("Referer", "https://player.cinezo.live/")
                    .containsKey("User-Agent");
            assertThat(source.headers().get("User-Agent")).contains("Chrome/130.0.0.0");
        });

        FakeProviderHttp.Request request = http.requestMatching("/movie/550.json");
        assertThat(request.url()).isEqualTo("https://punkflix.net/movie/550.json");
        assertThat(request.headers()).containsEntry("Accept", "application/json")
                .containsEntry("Referer", "https://player.cinezo.live/");
    }

    @Test
    void tvRequestUsesTheSeasonAndEpisodePath() {
        FakeProviderHttp http = new FakeProviderHttp(request -> FakeProviderHttp.text(200, """
                {"quality":{"resolution":"1920x1080"},"stream":{"hls":"https://cdn.example/tv/index.m3u8"}}
                """));
        List<StreamSource> sources = new CinezoProvider(http)
                .resolve(new ResolveRequest("tv", 1396L, 1, 1));

        assertThat(sources).singleElement()
                .satisfies(source -> assertThat(source.quality()).isEqualTo("1080p"));
        assertThat(http.requests()).singleElement()
                .satisfies(request -> assertThat(request.url())
                        .isEqualTo("https://punkflix.net/tv/1396/1/1.json"));
    }

    @Test
    void missingHlsFallsBackToOriginalOnlyWhenItIsAnM3u8() {
        FakeProviderHttp http = new FakeProviderHttp(request -> FakeProviderHttp.text(200, """
                {"quality":{"resolution":"1280x536"},
                 "stream":{"original":"https://cdn.example/original/index.m3u8?token=1",
                           "remux":"https://cdn.example/a/123/file"}}
                """));
        List<StreamSource> sources = new CinezoProvider(http).resolve(movie(550));

        assertThat(sources).singleElement().satisfies(source -> {
            assertThat(source.url()).isEqualTo("https://cdn.example/original/index.m3u8?token=1");
            assertThat(source.quality()).isEqualTo("536p");
            assertThat(source.format()).isEqualTo("hls");
        });
    }

    @Test
    void remuxAndAnOriginalMkvPathAreNeverReturned() {
        FakeProviderHttp http = new FakeProviderHttp(request -> FakeProviderHttp.text(200, """
                {"quality":{"resolution":"1920x1080"},
                 "stream":{"original":"https://cdn.example/a/123/file",
                           "remux":"https://cdn.example/a/123/file"}}
                """));

        assertThat(new CinezoProvider(http).resolve(movie(550))).isEmpty();
    }

    @Test
    void hlsIsPreferredOverTheRemuxWhenBothExist() {
        FakeProviderHttp http = new FakeProviderHttp(request -> FakeProviderHttp.text(200, MOVIE_JSON));

        assertThat(new CinezoProvider(http).resolve(movie(550)))
                .singleElement()
                .satisfies(source -> assertThat(source.url()).endsWith("index.m3u8?t=1797633000&s=deadbeef"));
    }

    @Test
    void aMalformedHlsFieldYieldsNothingRatherThanTheMkv() {
        FakeProviderHttp http = new FakeProviderHttp(request -> FakeProviderHttp.text(200, """
                {"quality":{"resolution":"1080p"},
                 "stream":{"hls":"not a url","original":"https://cdn.example/valid.m3u8"}}
                """));

        assertThat(new CinezoProvider(http).resolve(movie(550))).isEmpty();
    }

    @Test
    void unknownQualityBecomesAutoAnd4kBecomes2160p() {
        FakeProviderHttp auto = new FakeProviderHttp(request -> FakeProviderHttp.text(200, """
                {"stream":{"hls":"https://cdn.example/a.m3u8"}}
                """));
        assertThat(new CinezoProvider(auto).resolve(movie(550)).get(0).quality()).isEqualTo("auto");

        FakeProviderHttp fourK = new FakeProviderHttp(request -> FakeProviderHttp.text(200, """
                {"quality":{"resolution":"4K"},"stream":{"hls":"https://cdn.example/a.m3u8"}}
                """));
        assertThat(new CinezoProvider(fourK).resolve(movie(550)).get(0).quality()).isEqualTo("2160p");
    }

    @Test
    void aNonSuccessAnswerIsAnEmptyList() {
        FakeProviderHttp http = new FakeProviderHttp(request -> FakeProviderHttp.text(429, "{}"));

        assertThat(new CinezoProvider(http).resolve(movie(550))).isEmpty();
    }

    private static ResolveRequest movie(long tmdbId) {
        return new ResolveRequest("movie", tmdbId, null, null);
    }
}
