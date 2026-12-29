package io.github.ngquangdat.timetravel.autoconfigure;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;

import io.github.ngquangdat.timetravel.TimeTravel;
import io.github.ngquangdat.timetravel.db.Database;
import io.github.ngquangdat.timetravel.db.JdbcOverrideStore;
import io.github.ngquangdat.timetravel.jdk.CallScope;
import io.github.ngquangdat.timetravel.jdk.JdkClockPatcher;
import io.github.ngquangdat.timetravel.jdk.WeavingAgent;
import io.github.ngquangdat.timetravel.sql.TimeTravelDataSource;

/**
 * Starts time travel and wraps the application's data sources.
 *
 * <p>It is a {@link BeanPostProcessor} for two reasons: post-processors are created before ordinary beans,
 * so the override is already active while the application's own beans initialise; and it is the hook that
 * lets the starter wrap {@link DataSource} beans without any change in the application.
 */
public class TimeTravelBootstrap implements BeanPostProcessor, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(TimeTravelBootstrap.class);

    /** The locations AspectJ reads when this system property is not set. */
    private static final String WEAVER_CONFIGURATION_PROPERTY = "org.aspectj.weaver.loadtime.configuration";
    private static final String[] DEFAULT_WEAVER_CONFIGURATIONS =
            {"META-INF/aop.xml", "META-INF/aop-ajc.xml", "org/aspectj/aop.xml"};
    private static final String LIBRARY_PACKAGE = "io.github.ngquangdat.timetravel";
    private static final Pattern XML_COMMENT = Pattern.compile("(?s)<!--.*?-->");
    private static final Pattern INCLUDE_WITHIN = Pattern.compile("<include\\s+within\\s*=\\s*[\"']([^\"']*)[\"']");

    private final TimeTravelProperties properties;
    private final JdbcOverrideStore store;

    private final List<String> applicationPackages;

    public TimeTravelBootstrap(Environment environment) {
        this(environment, Collections.<String>emptyList());
    }

    /**
     * @param applicationPackages the application's own base packages, where direct calls to
     *                            System.currentTimeMillis() are overridden when no include-packages are set
     */
    public TimeTravelBootstrap(Environment environment, List<String> applicationPackages) {
        this.applicationPackages = applicationPackages;
        this.properties = Binder.get(environment)
                .bind("time-travel", TimeTravelProperties.class)
                .orElseGet(TimeTravelProperties::new);
        rejectForbiddenProfiles(environment);

        String url = firstNonEmpty(
                properties.getDatasource().getUrl(),
                environment.getProperty("spring.datasource.url"),
                environment.getProperty("spring.datasource.hikari.jdbc-url"));
        if (url == null) {
            throw new IllegalStateException("[time-travel] time-travel.enabled=true needs a database for the "
                    + "override table: set spring.datasource.url or time-travel.datasource.url");
        }
        Database database = Database.fromName(properties.getDatabase());
        if (database == null) {
            database = Database.fromJdbcUrl(url);
        }
        if (database == null) {
            throw new IllegalStateException("[time-travel] Unsupported database for the override table: " + url
                    + ". Supported: PostgreSQL, Oracle (set time-travel.database if the URL is not recognised)");
        }
        String username = firstNonEmpty(properties.getDatasource().getUsername(),
                environment.getProperty("spring.datasource.username"),
                environment.getProperty("spring.datasource.hikari.username"));
        String password = firstNonEmpty(properties.getDatasource().getPassword(),
                environment.getProperty("spring.datasource.password"),
                environment.getProperty("spring.datasource.hikari.password"));

        JdbcOverrideStore newStore = new JdbcOverrideStore(database, url, username, password,
                properties.getPoolSize(), properties.isTraceCalls());
        try {
            if (properties.isInitSchema()) {
                newStore.initSchema();
            }
        } catch (RuntimeException e) {
            newStore.close();
            throw e;
        }
        this.store = newStore;
        TimeTravel.install(newStore, properties.isInterceptLegacyApi());

        log.warn("[time-travel] ENABLED ({}). The current time seen by this application is controlled by the "
                + "time_travel_override table. Never enable this in production.", database);
        if (properties.getInterception() != TimeTravelProperties.Interception.ASPECTJ && patchJdkClock()) {
            return;
        }
        if (!WeavingAgent.isAttached()) {
            log.warn("[time-travel] The AspectJ weaving agent is not attached, so LocalDate.now() and friends are "
                    + "NOT overridden. Start the JVM with -javaagent:/path/to/aspectjweaver.jar (ignore this if "
                    + "you use compile-time weaving).");
        } else if (!applicationPackagesListedForWeaving()) {
            log.warn("[time-travel] The AspectJ weaving agent is attached, but no META-INF/aop.xml lists any "
                    + "application package, so none of your classes are woven and LocalDate.now() and friends "
                    + "are NOT overridden. Add src/main/resources/META-INF/aop.xml containing "
                    + "<aspectj><weaver><include within=\"com.mycompany..*\"/></weaver></aspectj>.");
        }
    }

    /**
     * Self-attach mode: patches the JDK's own clock so no JVM option and no aop.xml are needed.
     *
     * @return false when the JVM refused and the AspectJ way is the only one left
     */
    private boolean patchJdkClock() {
        List<String> notOverridden;
        try {
            notOverridden = JdkClockPatcher.install(TimeTravel.JDK_CLOCK_SUPPLIER);
        } catch (Throwable e) { // also LinkageError when byte-buddy-agent was excluded from the classpath
            String reason = "[time-travel] Cannot patch the JDK clock from inside the running JVM (" + e + "). "
                    + "Allow it with -XX:+EnableDynamicAgentLoading (or -Djdk.attach.allowAttachSelf=true) on a "
                    + "full JDK, or use AspectJ weaving: -javaagent:/path/to/aspectjweaver.jar plus a "
                    + "META-INF/aop.xml listing your packages.";
            if (properties.getInterception() == TimeTravelProperties.Interception.SELF_ATTACH) {
                TimeTravel.uninstall(store);
                store.close();
                throw new IllegalStateException(reason, e);
            }
            log.warn(reason);
            return false;
        }
        TimeTravelProperties.Scope scope = properties.getScope();
        TimeTravel.useJdkClock(new CallScope(scope.getIncludePackages(), scope.getExcludePackages()));
        log.info("[time-travel] The JDK clock is patched: java.time, new Date() and Calendar return the fake "
                + "time for {}.", scope.getIncludePackages().isEmpty()
                        ? "all callers except infrastructure (see time-travel.scope.*)"
                        : "callers in " + scope.getIncludePackages());
        if (!notOverridden.isEmpty()) {
            log.warn("[time-travel] On this JDK ({}) the patch does not reach: {}. Those keep the real time.",
                    System.getProperty("java.version"), notOverridden);
        }
        rewriteCurrentTimeMillisCalls(scope);
        return true;
    }

    /**
     * System.currentTimeMillis() cannot be patched inside the JDK, and every library uses it for timeouts, so
     * its call sites are rewritten only in the application's own classes: include-packages when set,
     * otherwise the packages Spring Boot detected.
     */
    private void rewriteCurrentTimeMillisCalls(TimeTravelProperties.Scope scope) {
        if (!properties.isInterceptLegacyApi()) {
            return;
        }
        List<String> packages = scope.getIncludePackages().isEmpty() ? applicationPackages
                : scope.getIncludePackages();
        if (packages.isEmpty()) {
            log.warn("[time-travel] Direct calls to System.currentTimeMillis() are NOT overridden: the "
                    + "application's packages are unknown. Set time-travel.scope.include-packages.");
            return;
        }
        try {
            List<String> failed = JdkClockPatcher.rewriteCurrentTimeMillisCalls(packages, scope.getExcludePackages());
            log.info("[time-travel] Direct calls to System.currentTimeMillis() are overridden in classes of {}.",
                    packages);
            if (!failed.isEmpty()) {
                log.warn("[time-travel] These classes could not be rewritten and keep the real "
                        + "System.currentTimeMillis(): {}", failed);
            }
        } catch (Throwable e) {
            log.warn("[time-travel] Direct calls to System.currentTimeMillis() are NOT overridden: {}", e.toString());
        }
    }

    /**
     * Whether some aop.xml on the classpath includes a package other than this library's own aspect package.
     * Without one the weaver has nothing to weave and stays silent about it, which is easy to miss.
     */
    private static boolean applicationPackagesListedForWeaving() {
        if (System.getProperty(WEAVER_CONFIGURATION_PROPERTY) != null) {
            return true; // custom configuration locations: do not second-guess them
        }
        ClassLoader classLoader = TimeTravelBootstrap.class.getClassLoader();
        try {
            for (String location : DEFAULT_WEAVER_CONFIGURATIONS) {
                Enumeration<URL> resources = classLoader.getResources(location);
                while (resources.hasMoreElements()) {
                    if (hasApplicationInclude(read(resources.nextElement()))) {
                        return true;
                    }
                }
            }
            return false;
        } catch (IOException e) {
            return true; // cannot tell, so do not warn
        }
    }

    /** @return true when the aop.xml content includes any package outside this library */
    static boolean hasApplicationInclude(String aopXml) {
        Matcher include = INCLUDE_WITHIN.matcher(XML_COMMENT.matcher(aopXml).replaceAll(""));
        while (include.find()) {
            if (!include.group(1).trim().startsWith(LIBRARY_PACKAGE)) {
                return true;
            }
        }
        return false;
    }

    private static String read(URL url) throws IOException {
        try (InputStream in = url.openStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[2048];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private void rejectForbiddenProfiles(Environment environment) {
        for (String active : environment.getActiveProfiles()) {
            for (String forbidden : properties.getForbiddenProfiles()) {
                if (active.equalsIgnoreCase(forbidden)) {
                    throw new IllegalStateException("[time-travel] time-travel.enabled=true is forbidden under the '"
                            + active + "' profile. Remove the setting, or change time-travel.forbidden-profiles "
                            + "if this really is not a production environment.");
                }
            }
        }
    }

    @Override
    public Object postProcessBeforeInitialization(Object bean, String beanName) {
        return bean;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (properties.isRewriteSql() && bean instanceof DataSource && !(bean instanceof TimeTravelDataSource)) {
            log.info("[time-travel] SQL time functions are rewritten for DataSource bean '{}'", beanName);
            return new TimeTravelDataSource((DataSource) bean);
        }
        return bean;
    }

    @Override
    public void destroy() {
        TimeTravel.uninstall(store);
        if (!TimeTravel.isInstalled() && properties.getInterception() != TimeTravelProperties.Interception.ASPECTJ) {
            JdkClockPatcher.uninstall();
        }
        store.close();
    }

    private static String firstNonEmpty(String... values) {
        for (String value : values) {
            if (value != null && !value.trim().isEmpty()) {
                return value;
            }
        }
        return null;
    }
}
