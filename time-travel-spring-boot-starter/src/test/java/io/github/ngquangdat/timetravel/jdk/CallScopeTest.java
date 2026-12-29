package io.github.ngquangdat.timetravel.jdk;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;

import org.junit.jupiter.api.Test;

class CallScopeTest {

    private static final StackTraceElement HOOK = frame("io.github.ngquangdat.timetravel.boot.ClockHook", "adjustInstant");
    private static final StackTraceElement CLOCK = frame("java.time.Clock", "currentInstant");
    private static final StackTraceElement INSTANT_NOW = frame("java.time.Instant", "now");
    private static final StackTraceElement LOCAL_DATE_NOW = frame("java.time.LocalDate", "now");
    private static final StackTraceElement DATE_INIT = frame("java.util.Date", "<init>");

    private static StackTraceElement frame(String type, String method) {
        return new StackTraceElement(type, method, null, 42);
    }

    /** Innermost first, like Throwable.getStackTrace(): the library's own frames, the hook, then the rest. */
    private static StackTraceElement[] stack(StackTraceElement... afterTheHook) {
        StackTraceElement[] stack = new StackTraceElement[afterTheHook.length + 3];
        stack[0] = frame("io.github.ngquangdat.timetravel.TimeTravel", "jdkClockInstantOrNull");
        stack[1] = frame("io.github.ngquangdat.timetravel.TimeTravel$1", "apply");
        stack[2] = HOOK;
        System.arraycopy(afterTheHook, 0, stack, 3, afterTheHook.length);
        return stack;
    }

    private static CallScope.CallSite resolve(CallScope scope, StackTraceElement... afterTheHook) {
        return scope.resolve(stack(afterTheHook));
    }

    @Test
    void applicationCodeIsInScopeAndDescribedForTheTrace() {
        CallScope.CallSite site = resolve(CallScope.defaults(), CLOCK, INSTANT_NOW, LOCAL_DATE_NOW,
                frame("com.acme.OrderService", "close"), frame("org.apache.catalina.core.StandardWrapper", "x"));

        assertThat(site).isNotNull();
        assertThat(site.api()).isEqualTo("LocalDate.now()");
        assertThat(site.caller()).isEqualTo("com.acme.OrderService.close:42");
    }

    @Test
    void thirdPartyLibrariesThatStampBusinessDataAreInScopeByDefault() {
        assertThat(resolve(CallScope.defaults(), CLOCK, frame("java.time.Clock$SystemClock", "instant"),
                frame("org.hibernate.generator.internal.CurrentTimestampGeneration", "generate"))).isNotNull();
        assertThat(resolve(CallScope.defaults(), CLOCK, frame("java.time.LocalDateTime", "now"),
                frame("org.springframework.data.auditing.CurrentDateTimeProvider", "getNow"))).isNotNull();
    }

    @Test
    void infrastructureKeepsTheRealClock() {
        for (String type : Arrays.asList("ch.qos.logback.classic.spi.LoggingEvent",
                "org.apache.catalina.session.StandardSession", "com.zaxxer.hikari.pool.HikariPool",
                "org.postgresql.jdbc.TimestampUtils", "oracle.jdbc.driver.T4CConnection",
                "org.springframework.security.oauth2.jwt.JwtTimestampValidator",
                "com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier", "software.amazon.awssdk.auth.signer.Aws4Signer",
                "org.springframework.boot.StartupInfoLogger")) {
            assertThat(resolve(CallScope.defaults(), CLOCK, INSTANT_NOW, frame(type, "x"))).as(type).isNull();
        }
    }

    @Test
    void jdkInternalUsesKeepTheRealClockWhoeverCalledThem() {
        // A TLS handshake started by application code checks the certificate dates with new Date().
        assertThat(resolve(CallScope.defaults(), DATE_INIT, frame("sun.security.x509.CertificateValidity", "valid"),
                frame("sun.security.ssl.X509TrustManagerImpl", "checkTrusted"),
                frame("com.acme.PaymentClient", "call"))).isNull();
        assertThat(resolve(CallScope.defaults(), frame("java.util.GregorianCalendar", "<init>"),
                frame("java.util.Calendar", "getInstance"), frame("java.text.SimpleDateFormat", "<init>"),
                frame("com.acme.Report", "render"))).isNull();
    }

    @Test
    void threadsRunningOnlyJdkCodeKeepTheRealClock() {
        assertThat(resolve(CallScope.defaults(), CLOCK, INSTANT_NOW, frame("java.lang.Thread", "run"))).isNull();
    }

    @Test
    void theLibraryItselfKeepsTheRealClock() {
        assertThat(resolve(CallScope.defaults(), CLOCK, INSTANT_NOW,
                frame("io.github.ngquangdat.timetravel.TimeTravel", "now"), frame("com.acme.OrderService", "close")))
                .isNull();
    }

    @Test
    void includePackagesIsAWhitelist() {
        CallScope scope = new CallScope(Arrays.asList("com.acme", "org.springframework.security..*"), null);

        assertThat(resolve(scope, CLOCK, INSTANT_NOW, frame("com.acme.OrderService", "close"))).isNotNull();
        assertThat(resolve(scope, CLOCK, INSTANT_NOW, frame("com.acme.OrderService$Inner", "close"))).isNotNull();
        assertThat(resolve(scope, CLOCK, INSTANT_NOW, frame("com.acmeother.Thing", "x"))).isNull();
        assertThat(resolve(scope, CLOCK, INSTANT_NOW, frame("org.hibernate.Thing", "x"))).isNull();
        assertThat(resolve(scope, CLOCK, INSTANT_NOW, frame("org.springframework.security.jwt.Thing", "x")))
                .as("listing a package brings it into scope even though it is excluded by default").isNotNull();
        assertThat(resolve(scope, DATE_INIT, frame("sun.security.x509.CertificateValidity", "valid"),
                frame("com.acme.PaymentClient", "call"))).as("JDK internal uses stay excluded").isNull();
    }

    @Test
    void excludePackagesAlwaysWins() {
        CallScope scope = new CallScope(Arrays.asList("com.acme"), Arrays.asList("com.acme.audit.*"));

        assertThat(resolve(scope, CLOCK, INSTANT_NOW, frame("com.acme.OrderService", "close"))).isNotNull();
        assertThat(resolve(scope, CLOCK, INSTANT_NOW, frame("com.acme.audit.Stamp", "now"))).isNull();
    }

    @Test
    void describesConstructorsNestedClocksAndWovenCallSites() {
        assertThat(resolve(CallScope.defaults(), DATE_INIT, frame("com.acme.A", "b")).api()).isEqualTo("new Date()");
        assertThat(resolve(CallScope.defaults(), CLOCK, frame("java.time.Clock$SystemClock", "instant"),
                frame("com.acme.A", "b")).api()).isEqualTo("Clock.instant()");
        // What the stack looks like when AspectJ has woven the call site and the aspect lets the call through.
        assertThat(resolve(CallScope.defaults(), CLOCK, INSTANT_NOW, frame("com.acme.A", "now_aroundBody0"),
                frame("com.acme.A$AjcClosure1", "run"), frame("org.aspectj.runtime.reflect.JoinPointImpl", "proceed"),
                frame("io.github.ngquangdat.timetravel.aspect.TimeTravelAspect", "javaTimeNow"),
                frame("com.acme.A", "now_aroundBody1$advice"), new StackTraceElement("com.acme.A", "today", null, -1),
                frame("com.acme.B", "caller")).caller()).isEqualTo("com.acme.A.today:42");
    }
}
