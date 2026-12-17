package com.tvpirate.backend.stream;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import com.tvpirate.backend.tmdb.TmdbClient;

/**
 * The .env switches are the whole reason a dead provider can be turned off
 * without a code change. vault:streaming-providers-deep-dive#provider-flags
 */
class ProviderFlagsTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner();

    @Test
    void aProviderIsRegisteredWhenItsFlagIsOn() {
        runner.withUserConfiguration(NetmirrorProvider.class)
                .withPropertyValues("app.providers.netmirror.enabled=true")
                .run(context -> assertThat(context).hasSingleBean(NetmirrorProvider.class));
    }

    @Test
    void aProviderIsAbsentWhenItsFlagIsOff() {
        runner.withUserConfiguration(NetmirrorProvider.class)
                .withPropertyValues("app.providers.netmirror.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(NetmirrorProvider.class));
    }

    @Test
    void vixsrcIsOffWhenTheFlagIsMissing() {
        runner.withUserConfiguration(VixsrcProvider.class)
                .run(context -> assertThat(context).doesNotHaveBean(VixsrcProvider.class));
    }

    @Test
    void cinezoIsRegisteredOnlyWhenItsFlagIsOn() {
        runner.withUserConfiguration(JdkProviderHttp.class, PublicTargetGuard.class, CinezoProvider.class)
                .withPropertyValues("app.providers.cinezo.enabled=true")
                .run(context -> assertThat(context).hasSingleBean(CinezoProvider.class));
        runner.withUserConfiguration(JdkProviderHttp.class, PublicTargetGuard.class, CinezoProvider.class)
                .withPropertyValues("app.providers.cinezo.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(CinezoProvider.class));
        runner.withUserConfiguration(JdkProviderHttp.class, PublicTargetGuard.class, CinezoProvider.class)
                .run(context -> assertThat(context).doesNotHaveBean(CinezoProvider.class));
    }

    @Test
    void rivestreamIsRegisteredOnlyWhenItsFlagIsOn() {
        runner.withUserConfiguration(JdkProviderHttp.class, PublicTargetGuard.class, RivestreamProvider.class)
                .withBean(TmdbClient.class, () -> new TmdbClient(null))
                .withPropertyValues("app.providers.rivestream.enabled=true")
                .run(context -> assertThat(context).hasSingleBean(RivestreamProvider.class));
        runner.withUserConfiguration(JdkProviderHttp.class, PublicTargetGuard.class, RivestreamProvider.class)
                .withBean(TmdbClient.class, () -> new TmdbClient(null))
                .withPropertyValues("app.providers.rivestream.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(RivestreamProvider.class));
        runner.withUserConfiguration(JdkProviderHttp.class, PublicTargetGuard.class, RivestreamProvider.class)
                .withBean(TmdbClient.class, () -> new TmdbClient(null))
                .run(context -> assertThat(context).doesNotHaveBean(RivestreamProvider.class));
    }

    @Test
    void movieboxIsRegisteredOnlyWhenItsFlagIsOn() {
        runner.withUserConfiguration(JdkProviderHttp.class, PublicTargetGuard.class, MovieboxProvider.class)
                .withBean(TmdbClient.class, () -> new TmdbClient(null))
                .withPropertyValues("app.providers.moviebox.enabled=true")
                .run(context -> assertThat(context).hasSingleBean(MovieboxProvider.class));
        runner.withUserConfiguration(JdkProviderHttp.class, PublicTargetGuard.class, MovieboxProvider.class)
                .withBean(TmdbClient.class, () -> new TmdbClient(null))
                .withPropertyValues("app.providers.moviebox.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(MovieboxProvider.class));
        runner.withUserConfiguration(JdkProviderHttp.class, PublicTargetGuard.class, MovieboxProvider.class)
                .withBean(TmdbClient.class, () -> new TmdbClient(null))
                .run(context -> assertThat(context).doesNotHaveBean(MovieboxProvider.class));
    }

    @Test
    void castleIsRegisteredOnlyWhenItsFlagIsOn() {
        runner.withUserConfiguration(JdkProviderHttp.class, PublicTargetGuard.class, CastleProvider.class)
                .withBean(TmdbClient.class, () -> new TmdbClient(null))
                .withPropertyValues("app.providers.castle.enabled=true")
                .run(context -> assertThat(context).hasSingleBean(CastleProvider.class));
        runner.withUserConfiguration(JdkProviderHttp.class, PublicTargetGuard.class, CastleProvider.class)
                .withBean(TmdbClient.class, () -> new TmdbClient(null))
                .withPropertyValues("app.providers.castle.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(CastleProvider.class));
        runner.withUserConfiguration(JdkProviderHttp.class, PublicTargetGuard.class, CastleProvider.class)
                .withBean(TmdbClient.class, () -> new TmdbClient(null))
                .run(context -> assertThat(context).doesNotHaveBean(CastleProvider.class));
    }

    @Test
    void movieshubhdIsRegisteredOnlyWhenItsFlagIsOn() {
        runner.withUserConfiguration(JdkProviderHttp.class, PublicTargetGuard.class, MovieshubhdProvider.class)
                .withPropertyValues("app.providers.movieshubhd.enabled=true")
                .run(context -> assertThat(context).hasSingleBean(MovieshubhdProvider.class));
        runner.withUserConfiguration(JdkProviderHttp.class, PublicTargetGuard.class, MovieshubhdProvider.class)
                .withPropertyValues("app.providers.movieshubhd.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(MovieshubhdProvider.class));
        runner.withUserConfiguration(JdkProviderHttp.class, PublicTargetGuard.class, MovieshubhdProvider.class)
                .run(context -> assertThat(context).doesNotHaveBean(MovieshubhdProvider.class));
    }

    @Test
    void bingrIsRegisteredOnlyWhenItsFlagIsOn() {
        runner.withUserConfiguration(JdkProviderHttp.class, PublicTargetGuard.class, BingrProvider.class)
                .withPropertyValues("app.providers.bingr.enabled=true")
                .run(context -> assertThat(context).hasSingleBean(BingrProvider.class));
        runner.withUserConfiguration(JdkProviderHttp.class, PublicTargetGuard.class, BingrProvider.class)
                .withPropertyValues("app.providers.bingr.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(BingrProvider.class));
        runner.withUserConfiguration(JdkProviderHttp.class, PublicTargetGuard.class, BingrProvider.class)
                .run(context -> assertThat(context).doesNotHaveBean(BingrProvider.class));
    }

    @Test
    void movixIsRegisteredOnlyWhenItsFlagIsOn() {
        runner.withUserConfiguration(JdkProviderHttp.class, PublicTargetGuard.class, MovixProvider.class)
                .withPropertyValues("app.providers.movix.enabled=true")
                .run(context -> assertThat(context).hasSingleBean(MovixProvider.class));
        runner.withUserConfiguration(JdkProviderHttp.class, PublicTargetGuard.class, MovixProvider.class)
                .withPropertyValues("app.providers.movix.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(MovixProvider.class));
        runner.withUserConfiguration(JdkProviderHttp.class, PublicTargetGuard.class, MovixProvider.class)
                .run(context -> assertThat(context).doesNotHaveBean(MovixProvider.class));
    }
}
