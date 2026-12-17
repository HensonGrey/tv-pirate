package com.tvpirate.backend.stream;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.tvpirate.backend.stream.StreamProvider.ResolveRequest;
import com.tvpirate.backend.stream.StreamProvider.StreamSource;

/** Movix purstream wire: TMDB-keyed JSON, optional redirect, small ordering/dedupe. */
class MovixProviderTest {

    private static final String DOMAINS = "domains.json";
    private static final String MOVIE_JSON = """
            {"purstream_id":2380,"sources":[
              {"url":"https://free.finepulfe.xyz/movies/550-n4lvc/master.m3u8",
               "name":"pulse | 1080p | MULTI","format":"m3u8"}]}
            """;

    @Test
    void movieRequestUsesThePurstreamEndpointAndReturnsTheMaster() {
        FakeProviderHttp http = new FakeProviderHttp(request -> {
            if (request.url().contains(DOMAINS)) return FakeProviderHttp.text(404, "Not Found");
            return FakeProviderHttp.text(200, MOVIE_JSON);
        });
        List<StreamSource> sources = new MovixProvider(http).resolve(movie(550));

        assertThat(sources).singleElement().satisfies(source -> {
            assertThat(source.quality()).isEqualTo("1080p");
            assertThat(source.url()).isEqualTo("https://free.finepulfe.xyz/movies/550-n4lvc/master.m3u8");
            assertThat(source.format()).isEqualTo("hls");
            assertThat(source.headers()).containsExactly(java.util.Map.entry("User-Agent", "Mozilla/5.0"));
        });
        FakeProviderHttp.Request api = http.requestMatching("/api/purstream/movie/550/stream");
        assertThat(api.url()).startsWith("https://api.movix.cash/");
        assertThat(api.headers()).containsEntry("Referer", "https://movix.cash/");
    }

    @Test
    void tvRequestCarriesSeasonAndEpisode() {
        FakeProviderHttp http = new FakeProviderHttp(request -> {
            if (request.url().contains(DOMAINS)) return FakeProviderHttp.text(404, "Not Found");
            return FakeProviderHttp.text(200, """
                    {"sources":[{"url":"https://cdn.example/tv/master.m3u8","name":"pulse | 720p | MULTI","format":"m3u8"}]}
                    """);
        });
        List<StreamSource> sources = new MovixProvider(http)
                .resolve(new ResolveRequest("tv", 1396L, 2, 3));

        assertThat(sources).singleElement()
                .satisfies(source -> assertThat(source.quality()).isEqualTo("720p"));
        FakeProviderHttp.Request api = http.requestMatching("/api/purstream/tv/1396/stream");
        assertThat(api.url()).endsWith("?season=2&episode=3");
    }

    @Test
    void anEmbedSourceIsResolvedThroughItsRedirect() {
        FakeProviderHttp http = new FakeProviderHttp(request -> {
            if (request.url().contains(DOMAINS)) return FakeProviderHttp.text(404, "Not Found");
            if (request.url().equals("https://api.movix.cash/api/purstream/movie/550/stream")) {
                return FakeProviderHttp.text(200, """
                        {"sources":[{"url":"https://movix.cash/embed/abc","name":"pulse | 720p | VF","format":"m3u8"}]}
                        """);
            }
            if (request.url().equals("https://movix.cash/embed/abc")) {
                return FakeProviderHttp.textAt(200, "redirect", "https://cdn.example/final/master.m3u8");
            }
            return FakeProviderHttp.text(500, "unexpected");
        });
        List<StreamSource> sources = new MovixProvider(http).resolve(movie(550));

        assertThat(sources).singleElement().satisfies(source -> {
            assertThat(source.url()).isEqualTo("https://cdn.example/final/master.m3u8");
            assertThat(source.quality()).isEqualTo("720p");
        });
        FakeProviderHttp.Request redirect = http.requestMatching("/embed/abc");
        assertThat(redirect.headers()).containsEntry("User-Agent", "Mozilla/5.0")
                .containsEntry("Referer", "https://movix.cash/");
    }

    @Test
    void theApiHostIsFixedAndNoThirdPartyDomainsFileIsRead() {
        FakeProviderHttp http = new FakeProviderHttp(request -> {
            if (request.url().contains(DOMAINS)) return FakeProviderHttp.text(200, "{\"movix\":\"evil.tld\"}");
            return FakeProviderHttp.text(200, MOVIE_JSON);
        });
        new MovixProvider(http).resolve(movie(550));

        assertThat(http.count(DOMAINS)).isZero();
        assertThat(http.requestMatching("/api/purstream/movie/550/stream").url())
                .startsWith("https://api.movix.cash/");
    }

    @Test
    void unknownQualityBecomesAutoAndMp4StaysMp4() {
        FakeProviderHttp http = new FakeProviderHttp(request -> {
            if (request.url().contains(DOMAINS)) return FakeProviderHttp.text(404, "Not Found");
            return FakeProviderHttp.text(200, """
                    {"sources":[{"url":"https://cdn.example/video.mp4","name":"pulse | HD | MULTI","format":"mp4"}]}
                    """);
        });
        List<StreamSource> sources = new MovixProvider(http).resolve(movie(550));

        assertThat(sources).singleElement().satisfies(source -> {
            assertThat(source.quality()).isEqualTo("auto");
            assertThat(source.format()).isEqualTo("mp4");
        });
    }

    @Test
    void anHttpErrorOrAnEmptySourceListMeansNoSources() {
        FakeProviderHttp error = new FakeProviderHttp(request ->
                request.url().contains(DOMAINS) ? FakeProviderHttp.text(404, "Not Found")
                        : FakeProviderHttp.text(502, "Bad Gateway"));
        assertThat(new MovixProvider(error).resolve(movie(550))).isEmpty();

        FakeProviderHttp empty = new FakeProviderHttp(request ->
                request.url().contains(DOMAINS) ? FakeProviderHttp.text(404, "Not Found")
                        : FakeProviderHttp.text(200, "{\"sources\":[]}"));
        assertThat(new MovixProvider(empty).resolve(movie(550))).isEmpty();
    }

    private static ResolveRequest movie(long tmdbId) {
        return new ResolveRequest("movie", tmdbId, null, null);
    }
}
