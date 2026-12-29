package com.example.demo;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * The AspectJ way (time-travel.interception=aspectj): the JVM runs with the weaving agent, the JDK is not
 * touched, and only the packages listed in META-INF/aop.xml are affected.
 */
@SpringBootTest(properties = {"time-travel.enabled=true", "time-travel.interception=aspectj",
        "spring.jpa.hibernate.ddl-auto=create-drop"})
class TimeTravelAspectJIntegrationTest extends AbstractTimeTravelIntegrationTest {

    @Override
    boolean thirdPartyLibrariesTravel() {
        return false;
    }

    @Override
    String injectedClockApi() {
        return "Clock.instant()";
    }

    @Test
    void theJdkIsNotTouched() {
        assertThat(JdkState.weavingAgentIsAttached()).isTrue();
        assertThat(JdkState.clockIsPatched()).isFalse();
    }
}
