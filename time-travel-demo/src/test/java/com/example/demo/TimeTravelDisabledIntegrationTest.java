package com.example.demo;

import static org.assertj.core.api.Assertions.assertThat;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;

import io.github.ngquangdat.timetravel.TimeTravel;
import io.github.ngquangdat.timetravel.autoconfigure.TimeTravelBootstrap;
import io.github.ngquangdat.timetravel.sql.TimeTravelDataSource;

/**
 * The production shape: the starter is on the classpath but time-travel.enabled is left at its default.
 * Nothing must happen: no bean, no table, no wrapped data source, and above all no patched JDK.
 */
@SpringBootTest(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
class TimeTravelDisabledIntegrationTest extends PostgresTestSupport {

    @Autowired
    private ApplicationContext context;
    @Autowired
    private DataSource dataSource;
    @Autowired
    private TimeService timeService;
    @Autowired
    private ContractMapper mapper;

    @Test
    void starterStaysCompletelyInactive() {
        assertThat(context.getBeanNamesForType(TimeTravelBootstrap.class)).isEmpty();
        assertThat(dataSource).isNotInstanceOf(TimeTravelDataSource.class);
        assertThat(TimeTravel.isInstalled()).isFalse();
        assertThat(JdkState.clockIsPatched()).as("the JDK clock is untouched").isFalse();

        assertThat(adminValue("select to_regclass('time_travel_override')::text", String.class))
                .as("no table is created").isNull();

        assertThat(timeService.today().getYear()).isLessThan(2090);
        assertThat(timeService.fromInjectedClock().getYear()).isLessThan(2090);
        assertThat(mapper.databaseCurrentDate().getYear()).isLessThan(2090);
    }
}
