# time-travel-spring-boot-starter

Make a Spring Boot application believe it is another date and time, without changing its code.

Existing code that calls `LocalDate.now()`, `LocalDateTime.now()`, `new Date()` and so on keeps compiling and
running as it is. In a development or test environment you set the time you want in one database row, and the
next call already returns it. In production the starter is off by default and does nothing.

```sql
-- "It is now 1 February 2027, 00:00."
UPDATE time_travel_override
SET enabled = true, travel_mode = 'FROZEN', target_time = '2027-02-01 00:00:00';
```

> **Never enable this in production.** It changes what the application believes the current time is.

## Status

| | |
|---|---|
| Java | 8 or later. The default (self-attach) way is tested on JDK 17 and JDK 27; not yet run on 8, 11 or 21. |
| Spring Boot | 2.7, 3.x and 4.x (compiled against the 2.7 API; integration tests pass on 3.4.5 and on 4.2.1; not yet run on 2.7) |
| PostgreSQL | supported, integration-tested against a real PostgreSQL 16 |
| Oracle | supported, **not yet run against a real Oracle database**: the SQL rewriter is unit-tested, the DDL script and trigger are not |
| Data access | JPA/Hibernate, MyBatis, `JdbcTemplate` (anything that uses the `DataSource` bean) |

## How it works

1. **Java side.** When time travel is enabled, the starter patches the JDK's own system clock inside the
   running JVM, so `java.time`, `new Date()` and `Calendar` return the fake time, and it rewrites the calls
   to `System.currentTimeMillis()` in your application's classes as they load. No JVM option and no extra
   file are needed. Code that needs the real clock (TLS, loggers, web servers, connection pools, ...) is left
   out, see [Scope](#scope-who-travels). When the starter is disabled the JDK is not touched at all.
2. **Database side.** The starter wraps your `DataSource` and replaces current-time functions in the SQL your
   application sends (`now()`, `current_date`, `SYSDATE`, ...) with a literal of the fake time.
3. **Control.** Both sides read the single row of `time_travel_override` on every call. There is no cache and
   no REST endpoint: you control everything with SQL, and a change applies to the very next call.

## Quick start

**1. Add the dependency**

```xml
<dependency>
    <groupId>io.github.ngquangdat</groupId>
    <artifactId>time-travel-spring-boot-starter</artifactId>
    <version>0.1.0</version>
</dependency>
```

**2. Enable it for the environments that need it** (it is `false` by default)

```yaml
# application-dev.yml
time-travel:
  enabled: true
```

That is all. Start the application the way you always do. At startup the starter creates its three tables
(if missing) and logs that time travel is enabled and that the JDK clock is patched.

### JVM notes

- **JDK 21 and later** print `WARNING: A Java agent has been loaded dynamically` at startup. It is harmless;
  `-XX:+EnableDynamicAgentLoading` silences it. The JDK announces that a future release will refuse dynamic
  loading unless that option is given.
- **The JVM must be able to attach to itself**: a full JDK (or a runtime image that contains the
  `jdk.attach` module), and no `-XX:-EnableDynamicAgentLoading` or `-XX:+DisableAttachMechanism`.
- **When the JVM refuses**, nothing fails: the starter logs a warning with the reason, `java.time` keeps the
  real time and SQL is still rewritten. Fix the JVM option, or use AspectJ weaving below. Set
  `time-travel.interception=self-attach` if you prefer a failed startup over a half-working one.

### `System.currentTimeMillis()`

Overridden in your application's own classes, with nothing to configure: a direct call such as
`long now = System.currentTimeMillis();` returns the overridden time, and is traced like any other call.

How: the method itself is built into the JVM and cannot be patched the way the JDK clock is, so the starter
rewrites the *calls* to it instead, in the classes of your application as they load. "Your application" means
the packages Spring Boot detects (where `@SpringBootApplication` is), or `time-travel.scope.include-packages`
when you set it.

Calls made from libraries keep the real time, on purpose: every library uses this method for timeouts,
connection pools and retries, and those must keep running on the real clock.

Not reached: the method reference `System::currentTimeMillis`, and classes outside those packages. Add the
package to `include-packages`, or use AspectJ weaving for it.

## Scope: who travels

The patched clock is shared by everything in the JVM, so the starter decides per call, from the caller:

- **By default every caller travels, except infrastructure**: logging (log timestamps stay real), web
  servers, connection pools and JDBC drivers, TLS and certificate checks, Spring Security and JWT libraries,
  HTTP clients, cloud SDKs, messaging clients, Spring Boot itself, and the JDK's internal uses of the clock.
  The full list is in `CallScope`.
  So your own code travels, and so do libraries that stamp business data: Hibernate `@CreationTimestamp`,
  Spring Data auditing (`@CreatedDate`), Bean Validation `@Future` / `@Past`.
- **`time-travel.scope.include-packages`** turns that into a whitelist: only these packages travel. Listing a
  package that is excluded by default (for example `org.springframework.security`) brings it in. It is also
  the list of packages whose `System.currentTimeMillis()` calls are rewritten.
- **`time-travel.scope.exclude-packages`** always keeps the real time for those packages.

```yaml
time-travel:
  enabled: true
  scope:
    include-packages: com.mycompany, org.hibernate, org.springframework.data
    exclude-packages: com.mycompany.billing.external
```

"The caller" is the first class outside the JDK on the call stack, i.e. the code that wrote
`LocalDate.now()`. A package name also matches its sub-packages.

Things to keep in mind: tokens from a real identity provider look expired after travelling forward, which
is why token validation keeps the real time by default. `@Scheduled` jobs do not fire for skipped time; call
the job method directly instead.

## The AspectJ way (optional)

Instead of patching the JDK, AspectJ can replace the calls at their call sites in the classes you choose. Use
it when the JVM cannot attach to itself, or when you want the JDK left untouched
(`time-travel.interception=aspectj`).

1. Add `src/main/resources/META-INF/aop.xml` listing the packages to weave:

   ```xml
   <!DOCTYPE aspectj PUBLIC "-//AspectJ//DTD//EN" "https://www.eclipse.org/aspectj/dtd/aspectj.dtd">
   <aspectj>
       <weaver>
           <include within="com.mycompany..*"/>
       </weaver>
   </aspectj>
   ```

2. Start the JVM with the AspectJ agent:

   ```bash
   java -javaagent:/path/to/aspectjweaver-1.9.24.jar -jar app.jar --spring.profiles.active=dev
   ```

The agent jar is already in your local Maven repository
(`~/.m2/repository/org/aspectj/aspectjweaver/<version>/`). Use a version that supports your JDK: AspectJ
1.9.24 works on Java 17 but cannot weave on Java 27.

Both steps are required. If the agent is missing, or it is attached but no `aop.xml` lists an application
package, nothing is woven; the starter logs a warning at startup in either case (only when the JDK clock is
not patched, otherwise there is nothing to warn about).

| | Default (self-attach) | AspectJ only (`interception=aspectj`) | Both |
|---|---|---|---|
| JVM option / extra file | none | `-javaagent` and `aop.xml` | `-javaagent` and `aop.xml` |
| `java.time`, `new Date()`, `Calendar` | all callers in scope | woven classes | all callers in scope |
| `System.currentTimeMillis()` | application packages | woven classes | application packages and woven classes |
| Libraries (`@CreationTimestamp`, `@CreatedDate`, ...) | yes | only if woven | yes |
| Classes modified in memory | 6 JDK clock classes, plus application classes that call `System.currentTimeMillis()` | woven classes | both |

## Controlling the time

Everything is in the single row of `time_travel_override`.

| Column | Meaning |
|---|---|
| `enabled` | `true` / `false` (Oracle: `1` / `0`). Off means real time everywhere. |
| `travel_mode` | `FROZEN` or `OFFSET` |
| `target_time` | FROZEN: the date-time every call returns, as wall-clock time in the application's time zone |
| `freeze_max_seconds` | FROZEN: how long the clock stays frozen (default 300). Must be greater than 0. |
| `offset_seconds` | OFFSET: seconds added to the real time. Negative goes back in time. |
| `note` | free text, copied into the audit table |
| `anchored_at`, `updated_by` | maintained by the trigger |

### FROZEN: always the same instant

```sql
UPDATE time_travel_override
SET enabled = true, travel_mode = 'FROZEN',
    target_time = '2027-02-01 00:00:00', freeze_max_seconds = 300;
```

Every call returns exactly `2027-02-01 00:00:00`.

A clock that never moves breaks code that waits for one: `while (now().isBefore(deadline))` would spin
forever. That is why `freeze_max_seconds` is mandatory. Once that many real seconds have passed since you set
the row, the clock resumes *from `target_time`* and runs at normal speed. Run the same `UPDATE` again to
freeze it again. While frozen, measured durations are zero.

To jump to a moment and let time run from there, use `freeze_max_seconds = 1`.

### OFFSET: the real clock, shifted

```sql
-- One day ahead, clock running
UPDATE time_travel_override
SET enabled = true, travel_mode = 'OFFSET', offset_seconds = 86400;

-- PostgreSQL: let the database compute the offset that makes "now" equal 2027-02-01 00:00
UPDATE time_travel_override
SET enabled = true, travel_mode = 'OFFSET',
    offset_seconds = EXTRACT(EPOCH FROM (timestamp '2027-02-01 00:00:00' - localtimestamp))::bigint;
```

### Back to real time

```sql
UPDATE time_travel_override SET enabled = false;
```

## Tracing what the library returned

**`time_travel_history`**: one row for every call the library answered with a fake time.

| Column | Meaning |
|---|---|
| `called_at` | when the call really happened (real time) |
| `returned_time` | what the library returned |
| `travel_mode` | `FROZEN` or `OFFSET` |
| `api` | `LocalDate.now()`, `Instant.now()`, `new Date()`, `System.currentTimeMillis()`, `SQL`, ... |
| `caller` | `com.mycompany.OrderService.close:42`, or the SQL statement (first 500 characters) |
| `thread_name` | the calling thread |

```sql
SELECT called_at, returned_time, api, caller FROM time_travel_history ORDER BY id DESC LIMIT 50;
```

This costs one extra `INSERT` per call and the table grows quickly. Truncate it when you like, or switch it
off with `time-travel.trace-calls=false`.

**`time_travel_audit`**: one row for every change of the override row (who, when in real time, old and new
values). It is written by a database trigger, so edits made from any SQL client are recorded.

## Configuration

| Property | Default | |
|---|---|---|
| `time-travel.enabled` | `false` | Master switch. When false the starter registers no beans at all. |
| `time-travel.init-schema` | `true` | Create the tables and trigger at startup if missing. |
| `time-travel.rewrite-sql` | `true` | Rewrite current-time functions in SQL. |
| `time-travel.trace-calls` | `true` | Write `time_travel_history`. |
| `time-travel.interception` | `auto` | `auto`: patch the JDK clock, fall back to AspectJ weaving if the JVM refuses. `self-attach`: the same, but fail the startup instead of falling back. `aspectj`: never touch the JDK. |
| `time-travel.scope.include-packages` | empty | Only these packages travel (self-attach). Empty: every caller except infrastructure, and for `System.currentTimeMillis()` the application's own packages. |
| `time-travel.scope.exclude-packages` | empty | These packages keep the real time (self-attach). |
| `time-travel.intercept-legacy-api` | `true` | Also override `new Date()`, `Calendar` and `System.currentTimeMillis()`. |
| `time-travel.forbidden-profiles` | `prod, production` | Startup fails if enabled under one of these profiles. |
| `time-travel.pool-size` | `3` | Dedicated connections for reading the override row. |
| `time-travel.database` | detected | `postgresql` or `oracle`, when the JDBC URL is not recognised. |
| `time-travel.datasource.url` / `username` / `password` | `spring.datasource.*` | Where the tables live. Set these when the application has several data sources. |

To create the tables yourself, set `init-schema=false` and run `schema-postgresql.sql` or `schema-oracle.sql`
from the jar (`io/github/ngquangdat/timetravel/`).

## What is covered

**Java**: `now()` on every `java.time` type (`LocalDate`, `LocalDateTime`, `LocalTime`, `ZonedDateTime`,
`OffsetDateTime`, `Instant`, `Year`, `YearMonth`, ...), with or without a `ZoneId`; every system `Clock`
(`Clock.systemDefaultZone()`, `Clock.systemUTC()`, `Clock.system(zone)`, an injected `Clock` bean) including
`clock.millis()`; `new Date()`; `Calendar.getInstance()`; `new GregorianCalendar()`;
`System.currentTimeMillis()` called from the application's own packages.

**PostgreSQL**: `now()`, `current_timestamp`, `current_date`, `current_time`, `localtimestamp`, `localtime`,
`transaction_timestamp()`, `statement_timestamp()`, `clock_timestamp()`.

**Oracle**: `SYSDATE`, `SYSTIMESTAMP`, `CURRENT_DATE`, `CURRENT_TIMESTAMP`, `LOCALTIMESTAMP`.

## What is not covered

- **Code running inside the database**: column `DEFAULT`s, triggers, views, functions and procedures still
  see the real time. Only SQL text sent by the application is rewritten, and only DML (`SELECT`, `INSERT`,
  `UPDATE`, `DELETE`, `WITH`, `MERGE`, `VALUES`); DDL and procedure calls are never touched.
- **`System.currentTimeMillis()` called from libraries**, and the method reference
  `System::currentTimeMillis`.
- **Fixed or custom clocks**: `LocalDate.now(Clock.fixed(...))` and `Clock` subclasses that do not read a
  system clock return whatever they return.
- **Infrastructure and excluded packages**, see [Scope](#scope-who-travels).
- **`System.nanoTime()`**, which is left alone on purpose.
- **PostgreSQL special strings** such as `'now'::timestamp` and `'today'::date`.
- **Column labels in expressions**: `SELECT now()` and `SELECT SYSDATE FROM DUAL` keep their label, but
  an unaliased expression such as `SELECT now() - interval '1 day'` gets a different generated label.
- **Oracle `SYSDATE` / `SYSTIMESTAMP`** are replaced with the application's wall-clock time, which equals
  Oracle's behaviour only when the application and the database server are in the same time zone.

## Good to know

- Every overridden call does one database round trip (two with tracing). That is fine for development, and
  the reason this must not run in production.
- If the override table cannot be read, calls fall back to the real time and a warning is logged.
- After travelling forward and back, your database contains rows dated in the future. Use an environment you
  can reset.
- All application instances that share the database share the same fake time.
- PostgreSQL `now()` is constant within a transaction; the rewritten literal is taken per statement, so in
  OFFSET mode two statements of one transaction can differ by a few milliseconds.
- With the default scope, libraries that read the clock for themselves are traced too. For example Hibernate
  writes three `time_travel_history` rows while it starts. Use `include-packages` if you only want your own
  code in the trace.
- While frozen, `System.currentTimeMillis()` does not move in your classes either, so durations measured
  with it are zero. `System.nanoTime()` is never touched.
- The JDK patch lives in memory only and adds one static call to six JDK classes (`Clock`, its two system
  clocks, `Date`, `GregorianCalendar` and the calendar provider). It is checked at startup: if an API is not
  reached on your JDK, the starter says so in the log instead of silently returning the real time.
- Compile-time weaving (`aspectj-maven-plugin` with this jar as an aspect library) is another way to use
  AspectJ without a `-javaagent`. It has not been tested yet. The woven calls fall through to the real time
  whenever the starter is disabled.

## Build and test

```bash
mvn verify
```

This runs the unit tests of the starter and the integration tests of `time-travel-demo`, a plain Spring Boot
application using JPA, MyBatis and `JdbcTemplate`. The integration tests start a real PostgreSQL from the
test JVM (no Docker needed) and run the same scenarios three times: in a plain JVM (self-attach), with the
AspectJ agent only, and with both.

To try the demo by hand, start it with the `dev` profile against your own PostgreSQL, then open `GET /time`
while you change the override row.

## Publishing

The group id and root Java package are `io.github.ngquangdat`, the Maven Central namespace that belongs to
the GitHub account hosting this repository. The `release` profile adds what Maven Central requires: source
and javadoc jars, GPG signatures and the upload to the Central Portal.

One-time setup on the releasing machine:

1. Sign in at [central.sonatype.com](https://central.sonatype.com) with the GitHub account, which verifies
   the `io.github.ngquangdat` namespace, and generate a user token.
2. Put the token in `~/.m2/settings.xml` as a `<server>` with the id `central`.
3. Install GnuPG, create a key and send its public part to a key server (`keyserver.ubuntu.com`).

Each release:

1. Set the release version (no `-SNAPSHOT`) in the three POMs and commit.
2. Build, sign and upload the parent and the starter (the demo is never published):

   ```bash
   mvn -Prelease -pl .,time-travel-spring-boot-starter deploy
   ```

3. Review the deployment in the Central Portal and press **Publish**. A published version can never be
   changed or removed.

## Contributing

Issues and pull requests are welcome. Adding a database means: a `Database` enum entry (lookup and trace
SQL), a `schema-<db>.sql` script, and a `SqlRewriter` subclass with its unit tests.

## License

Licensed under the [Apache License, Version 2.0](LICENSE).
