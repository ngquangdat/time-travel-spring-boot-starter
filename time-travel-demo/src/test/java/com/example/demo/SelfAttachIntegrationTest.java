package com.example.demo;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * The default way: the only thing done is time-travel.enabled=true. This JVM has no -javaagent option, so
 * nothing is woven and the aop.xml of the application is never read.
 */
@SpringBootTest(properties = {"time-travel.enabled=true", "spring.jpa.hibernate.ddl-auto=create-drop"})
class SelfAttachIntegrationTest extends AbstractTimeTravelIntegrationTest {

    @Override
    boolean thirdPartyLibrariesTravel() {
        return true;
    }

    @Override
    String injectedClockApi() {
        return "LocalDateTime.now()";
    }

    @Test
    void theJdkClockIsPatchedWithoutAnyAgentOption() {
        assertThat(JdkState.weavingAgentIsAttached()).isFalse();
        assertThat(JdkState.clockIsPatched()).isTrue();
    }
}
