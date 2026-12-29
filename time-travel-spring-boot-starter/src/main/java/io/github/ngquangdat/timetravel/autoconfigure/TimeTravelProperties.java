package io.github.ngquangdat.timetravel.autoconfigure;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Settings under {@code time-travel.*}. Everything is off unless {@code time-travel.enabled=true}. */
@ConfigurationProperties(prefix = "time-travel")
public class TimeTravelProperties {

    /** Master switch. Leave it false (the default) in production. */
    private boolean enabled = false;

    /** Create the override table, the history table and the audit trigger at startup when missing. */
    private boolean initSchema = true;

    /** Replace the database's current-time functions in SQL sent by the application. */
    private boolean rewriteSql = true;

    /**
     * How Java code gets the fake time. AUTO: patch the JDK clock at startup (no JVM option, no aop.xml) and
     * fall back to AspectJ weaving when the JVM refuses. SELF_ATTACH: the same, but fail the startup instead
     * of falling back. ASPECTJ: never touch the JDK; only classes woven by AspectJ are affected.
     */
    private Interception interception = Interception.AUTO;

    /** Also override new Date(), Calendar.getInstance() and System.currentTimeMillis(). */
    private boolean interceptLegacyApi = true;

    /**
     * Write one time_travel_history row for every call answered with a fake time (what was asked, from
     * where, what was returned). Costs one extra INSERT per call and the table grows quickly.
     */
    private boolean traceCalls = true;

    /** The application refuses to start when time travel is enabled under one of these profiles. */
    private List<String> forbiddenProfiles = new ArrayList<>(Arrays.asList("prod", "production"));

    /** Size of the dedicated connection pool used to read the override table. */
    private int poolSize = 3;

    /** Database holding the override table: postgresql or oracle. Detected from the JDBC URL when empty. */
    private String database;

    private final Datasource datasource = new Datasource();

    private final Scope scope = new Scope();

    public Interception getInterception() {
        return interception;
    }

    public void setInterception(Interception interception) {
        this.interception = interception;
    }

    public Scope getScope() {
        return scope;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isInitSchema() {
        return initSchema;
    }

    public void setInitSchema(boolean initSchema) {
        this.initSchema = initSchema;
    }

    public boolean isRewriteSql() {
        return rewriteSql;
    }

    public void setRewriteSql(boolean rewriteSql) {
        this.rewriteSql = rewriteSql;
    }

    public boolean isInterceptLegacyApi() {
        return interceptLegacyApi;
    }

    public void setInterceptLegacyApi(boolean interceptLegacyApi) {
        this.interceptLegacyApi = interceptLegacyApi;
    }

    public boolean isTraceCalls() {
        return traceCalls;
    }

    public void setTraceCalls(boolean traceCalls) {
        this.traceCalls = traceCalls;
    }

    public List<String> getForbiddenProfiles() {
        return forbiddenProfiles;
    }

    public void setForbiddenProfiles(List<String> forbiddenProfiles) {
        this.forbiddenProfiles = forbiddenProfiles;
    }

    public int getPoolSize() {
        return poolSize;
    }

    public void setPoolSize(int poolSize) {
        this.poolSize = poolSize;
    }

    public String getDatabase() {
        return database;
    }

    public void setDatabase(String database) {
        this.database = database;
    }

    public Datasource getDatasource() {
        return datasource;
    }

    public enum Interception {
        AUTO, SELF_ATTACH, ASPECTJ
    }

    /**
     * Which callers travel in time when the JDK clock is patched. Not used with AspectJ weaving, where the
     * aop.xml includes decide.
     */
    public static class Scope {

        /**
         * Only code in these packages gets the fake time, e.g. com.mycompany, org.hibernate. Empty (the
         * default) means every caller except infrastructure that needs the real clock: loggers, web servers,
         * connection pools and JDBC drivers, TLS, token validation, HTTP clients and cloud SDKs. Direct calls
         * to System.currentTimeMillis() are narrower: when this is empty they are only overridden in the
         * application's own packages (where @SpringBootApplication is).
         */
        private List<String> includePackages = new ArrayList<>();

        /** Code in these packages always keeps the real time. */
        private List<String> excludePackages = new ArrayList<>();

        public List<String> getIncludePackages() {
            return includePackages;
        }

        public void setIncludePackages(List<String> includePackages) {
            this.includePackages = includePackages;
        }

        public List<String> getExcludePackages() {
            return excludePackages;
        }

        public void setExcludePackages(List<String> excludePackages) {
            this.excludePackages = excludePackages;
        }
    }

    /** Connection for the override table. Each value falls back to the matching {@code spring.datasource.*}. */
    public static class Datasource {

        private String url;
        private String username;
        private String password;

        public String getUrl() {
            return url;
        }

        public void setUrl(String url) {
            this.url = url;
        }

        public String getUsername() {
            return username;
        }

        public void setUsername(String username) {
            this.username = username;
        }

        public String getPassword() {
            return password;
        }

        public void setPassword(String password) {
            this.password = password;
        }
    }
}
