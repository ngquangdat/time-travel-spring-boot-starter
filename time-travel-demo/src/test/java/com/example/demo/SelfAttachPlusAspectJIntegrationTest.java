package com.example.demo;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * Both together: the JDK clock is patched (the default) and the JVM also runs with the weaving agent. Every
 * call must still be answered and traced exactly once.
 */
@SpringBootTest(properties = {"time-travel.enabled=true", "spring.jpa.hibernate.ddl-auto=create-drop"})
class SelfAttachPlusAspectJIntegrationTest extends AbstractTimeTravelIntegrationTest {

    @Override
    boolean thirdPartyLibrariesTravel() {
        return true;
    }

    @Override
    String injectedClockApi() {
        return "LocalDateTime.now()";
    }

    @Test
    void bothAreActive() {
        assertThat(JdkState.weavingAgentIsAttached()).isTrue();
        assertThat(JdkState.clockIsPatched()).isTrue();
    }
}
