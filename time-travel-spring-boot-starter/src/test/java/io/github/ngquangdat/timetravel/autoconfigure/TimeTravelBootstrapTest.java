package io.github.ngquangdat.timetravel.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Scanner;

import org.junit.jupiter.api.Test;

class TimeTravelBootstrapTest {

    @Test
    void theLibrarysOwnAopXmlIsNotAnApplicationInclude() throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/META-INF/aop.xml");
             Scanner scanner = new Scanner(in, StandardCharsets.UTF_8.name()).useDelimiter("\\A")) {
            // Its comment even shows an example <include>, which must not count.
            assertThat(TimeTravelBootstrap.hasApplicationInclude(scanner.next())).isFalse();
        }
    }

    @Test
    void anApplicationPackageCounts() {
        assertThat(TimeTravelBootstrap.hasApplicationInclude(
                "<aspectj><weaver><include within=\"com.mycompany..*\"/></weaver></aspectj>")).isTrue();
        assertThat(TimeTravelBootstrap.hasApplicationInclude(
                "<aspectj><weaver options='-verbose'>\n  <include\n     within = 'org.acme.billing..*' />\n"
                        + "</weaver></aspectj>")).isTrue();
    }

    @Test
    void commentsExcludesAndEmptyFilesDoNotCount() {
        assertThat(TimeTravelBootstrap.hasApplicationInclude(
                "<aspectj><weaver><!-- <include within=\"com.mycompany..*\"/> --></weaver></aspectj>")).isFalse();
        assertThat(TimeTravelBootstrap.hasApplicationInclude(
                "<aspectj><weaver><exclude within=\"com.mycompany..*\"/></weaver></aspectj>")).isFalse();
        assertThat(TimeTravelBootstrap.hasApplicationInclude("<aspectj/>")).isFalse();
    }
}
