package io.github.ngquangdat.timetravel.aspect;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Calendar;
import java.util.Date;

import org.aspectj.lang.JoinPoint;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.Signature;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.annotation.Pointcut;
import org.aspectj.lang.reflect.SourceLocation;

import io.github.ngquangdat.timetravel.TimeTravel;
import io.github.ngquangdat.timetravel.TimeTravelClock;

/**
 * Replaces "current time" calls at their call sites in woven application classes.
 *
 * <p>These are {@code call} pointcuts: AspectJ rewrites the bytecode of the <em>calling</em> class, the
 * JDK itself is never modified. Which classes get woven is decided by the {@code <include>} entries of the
 * application's {@code META-INF/aop.xml} (load-time weaving) or by the build (compile-time weaving).
 *
 * <p>Every advice falls through to the original call when the starter is disabled or no override is active.
 *
 * <p>When the JDK's own clock is patched (self-attach mode) the original calls already return the fake time
 * and the advices let them through. {@code System.currentTimeMillis()} is still answered here for woven
 * call sites, also in classes outside the packages that self-attach mode rewrites.
 */
@Aspect
public class TimeTravelAspect {

    /** Never advise the library itself, otherwise reading the real clock would recurse. */
    @Pointcut("!within(io.github.ngquangdat.timetravel..*)")
    public void outsideLibrary() {
    }

    /**
     * {@code LocalDate.now()}, {@code LocalDateTime.now(zone)}, {@code Instant.now()}, {@code YearMonth.now()},
     * {@code java.time.chrono.*.now()} ... Calls that pass an explicit {@code Clock} are left alone.
     */
    @Around("call(public static * java.time..*.now(..)) && outsideLibrary()")
    public Object javaTimeNow(ProceedingJoinPoint pjp, JoinPoint.EnclosingStaticPart enclosing) throws Throwable {
        if (!TimeTravel.isInstalled() || TimeTravel.isJdkClockPatched()) {
            return pjp.proceed();
        }
        Object[] args = pjp.getArgs();
        ZoneId zone;
        if (args.length == 0) {
            zone = ZoneId.systemDefault();
        } else if (args.length == 1 && args[0] instanceof ZoneId) {
            zone = (ZoneId) args[0];
        } else {
            return pjp.proceed();
        }
        Method nowWithClock;
        try {
            nowWithClock = pjp.getSignature().getDeclaringType().getMethod("now", Clock.class);
        } catch (NoSuchMethodException e) {
            return pjp.proceed();
        }
        Instant fake = TimeTravel.fakeInstantOrNull(api(pjp), caller(pjp, enclosing));
        if (fake == null) {
            return pjp.proceed();
        }
        try {
            return nowWithClock.invoke(null, Clock.fixed(fake, zone));
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    /** System clocks created in application code (for example a {@code Clock} bean) follow the override too. */
    @Around("(call(public static java.time.Clock java.time.Clock.systemDefaultZone())"
            + " || call(public static java.time.Clock java.time.Clock.systemUTC())"
            + " || call(public static java.time.Clock java.time.Clock.system(java.time.ZoneId)))"
            + " && outsideLibrary()")
    public Object systemClock(ProceedingJoinPoint pjp) throws Throwable {
        Clock real = (Clock) pjp.proceed();
        return TimeTravel.isInstalled() && !TimeTravel.isJdkClockPatched()
                ? new TimeTravelClock(real.getZone()) : real;
    }

    @Around("call(public static long java.lang.System.currentTimeMillis()) && outsideLibrary()")
    public Object currentTimeMillis(ProceedingJoinPoint pjp, JoinPoint.EnclosingStaticPart enclosing)
            throws Throwable {
        Instant fake = legacyFakeInstant(pjp, enclosing);
        return fake != null ? (Object) fake.toEpochMilli() : pjp.proceed();
    }

    @Around("call(java.util.Date.new()) && outsideLibrary()")
    public Object newDate(ProceedingJoinPoint pjp, JoinPoint.EnclosingStaticPart enclosing) throws Throwable {
        if (TimeTravel.isJdkClockPatched()) {
            return pjp.proceed();
        }
        Instant fake = legacyFakeInstant(pjp, enclosing);
        return fake != null ? new Date(fake.toEpochMilli()) : pjp.proceed();
    }

    @Around("(call(public static java.util.Calendar java.util.Calendar.getInstance(..))"
            + " || call(java.util.GregorianCalendar.new())"
            + " || call(java.util.GregorianCalendar.new(java.util.TimeZone))"
            + " || call(java.util.GregorianCalendar.new(java.util.Locale))"
            + " || call(java.util.GregorianCalendar.new(java.util.TimeZone, java.util.Locale)))"
            + " && outsideLibrary()")
    public Object calendarNow(ProceedingJoinPoint pjp, JoinPoint.EnclosingStaticPart enclosing) throws Throwable {
        Object calendar = pjp.proceed();
        if (TimeTravel.isJdkClockPatched()) {
            return calendar;
        }
        Instant fake = legacyFakeInstant(pjp, enclosing);
        if (fake != null && calendar instanceof Calendar) {
            ((Calendar) calendar).setTimeInMillis(fake.toEpochMilli());
        }
        return calendar;
    }

    private static Instant legacyFakeInstant(ProceedingJoinPoint pjp, JoinPoint.EnclosingStaticPart enclosing) {
        if (!TimeTravel.isInstalled() || !TimeTravel.isLegacyApiIntercepted()) {
            return null;
        }
        return TimeTravel.fakeInstantOrNull(api(pjp), caller(pjp, enclosing));
    }

    /** For the call trace, e.g. {@code LocalDate.now()} or {@code Date()}. */
    private static String api(ProceedingJoinPoint pjp) {
        return pjp.getSignature().toShortString();
    }

    /** For the call trace: the method containing the call site, e.g. {@code com.acme.OrderService.close:42}. */
    private static String caller(ProceedingJoinPoint pjp, JoinPoint.EnclosingStaticPart enclosing) {
        Signature method = enclosing.getSignature();
        SourceLocation location = pjp.getSourceLocation();
        String line = location != null && location.getLine() > 0 ? ":" + location.getLine() : "";
        return method.getDeclaringTypeName() + "." + method.getName() + line;
    }
}
