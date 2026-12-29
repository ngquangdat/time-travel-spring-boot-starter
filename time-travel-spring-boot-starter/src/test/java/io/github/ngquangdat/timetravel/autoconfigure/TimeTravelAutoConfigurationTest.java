package io.github.ngquangdat.timetravel.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.NestedExceptionUtils;

import io.github.ngquangdat.timetravel.TimeTravel;

class TimeTravelAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(TimeTravelAutoConfiguration.class));

    private static String rootMessage(Throwable failure) {
        return NestedExceptionUtils.getMostSpecificCause(failure).getMessage();
    }

    @Test
    void doesNothingByDefault() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(TimeTravelBootstrap.class);
            assertThat(context).doesNotHaveBean(TimeTravelProperties.class);
            assertThat(TimeTravel.isInstalled()).isFalse();
        });
    }

    @Test
    void doesNothingWhenExplicitlyDisabled() {
        runner.withPropertyValues("time-travel.enabled=false", "spring.datasource.url=jdbc:postgresql://x/y")
                .run(context -> assertThat(context).doesNotHaveBean(TimeTravelBootstrap.class));
    }

    @Test
    void refusesToStartUnderAProductionProfile() {
        runner.withPropertyValues(
                        "time-travel.enabled=true",
                        "spring.profiles.active=prod",
                        "spring.datasource.url=jdbc:postgresql://localhost:1/none")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(rootMessage(context.getStartupFailure())).contains("forbidden under the 'prod' profile");
                    assertThat(TimeTravel.isInstalled()).isFalse();
                });
    }

    @Test
    void refusesAnUnsupportedDatabase() {
        runner.withPropertyValues("time-travel.enabled=true", "spring.datasource.url=jdbc:mysql://localhost/db")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(rootMessage(context.getStartupFailure())).contains("Unsupported database");
                });
    }

    @Test
    void needsADatabaseUrl() {
        runner.withPropertyValues("time-travel.enabled=true")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(rootMessage(context.getStartupFailure())).contains("spring.datasource.url");
                });
    }
}
