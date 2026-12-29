package io.github.ngquangdat.timetravel.autoconfigure;

import java.util.Collections;
import java.util.List;

import org.springframework.beans.factory.BeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurationPackages;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/**
 * Registers nothing at all unless {@code time-travel.enabled=true}: no beans, no connection pool, no
 * data source wrapper.
 */
@AutoConfiguration
@ConditionalOnClass(name = {"com.zaxxer.hikari.HikariDataSource",
        "org.springframework.jdbc.datasource.DelegatingDataSource"})
@ConditionalOnProperty(prefix = "time-travel", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(TimeTravelProperties.class)
public class TimeTravelAutoConfiguration {

    /** Static so the post-processor can be created early without initialising this configuration class. */
    @Bean
    public static TimeTravelBootstrap timeTravelBootstrap(Environment environment, BeanFactory beanFactory) {
        return new TimeTravelBootstrap(environment, applicationPackages(beanFactory));
    }

    /** The packages Spring Boot treats as the application's own: where @SpringBootApplication lives. */
    private static List<String> applicationPackages(BeanFactory beanFactory) {
        try {
            if (AutoConfigurationPackages.has(beanFactory)) {
                return AutoConfigurationPackages.get(beanFactory);
            }
        } catch (RuntimeException e) {
            // not a Spring Boot application context: fall through
        }
        return Collections.emptyList();
    }
}
