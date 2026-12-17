package com.tvpirate.backend.stream;

import java.util.List;

import com.tvpirate.backend.tmdb.TmdbClient;

/** TmdbClient with the network methods overridden by test fixtures. */
final class TestTmdbClient extends TmdbClient {

    TmdbMovieDetail movie;
    TmdbTvDetail tv;
    TmdbSeasonDetail season;

    TestTmdbClient() {
        super(null);
    }

    @Override
    public TmdbMovieDetail movieDetail(long id) {
        return movie;
    }

    @Override
    public TmdbTvDetail tvDetail(long id) {
        return tv;
    }

    @Override
    public TmdbSeasonDetail tvSeason(long id, int seasonNumber) {
        return season;
    }

    @Override
    public String imdbId(String type, long id) {
        return null;
    }

    static TmdbMovieDetail movie(long id, String title, String originalTitle, String language,
                                 String releaseDate) {
        return new TmdbMovieDetail(id, title, "", null, null, 0.0, List.of(), releaseDate, null,
                originalTitle, language);
    }

    static TmdbTvDetail tv(long id, String name, String originalName, String language,
                           String firstAirDate, List<TmdbSeasonSummary> seasons) {
        return new TmdbTvDetail(id, name, "", null, null, 0.0, List.of(), firstAirDate, null,
                null, null, originalName, language, seasons);
    }

    static TmdbSeasonDetail season(Integer seasonNumber, List<TmdbEpisode> episodes) {
        return new TmdbSeasonDetail(seasonNumber, "", null, episodes);
    }

    static TmdbEpisode episode(int number) {
        return new TmdbEpisode(number, "", "", null, null);
    }

    static TmdbSeasonSummary seasonSummary(int seasonNumber, int episodeCount) {
        return new TmdbSeasonSummary(seasonNumber, episodeCount);
    }
}
