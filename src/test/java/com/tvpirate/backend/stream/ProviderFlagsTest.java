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
}
