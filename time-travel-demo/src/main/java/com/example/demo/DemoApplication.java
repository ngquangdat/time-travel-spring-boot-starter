package com.example.demo;

import java.time.Clock;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

/**
 * An ordinary application that calls LocalDate.now() and friends directly. Nothing in this module refers to
 * the time-travel starter in code: it is only on the classpath, plus META-INF/aop.xml and application.yml.
 */
@SpringBootApplication
public class DemoApplication {

    public static void main(String[] args) {
        SpringApplication.run(DemoApplication.class, args);
    }

    /** The "clean" way to get the time; the starter covers it as well. */
    @Bean
    public Clock clock() {
        return Clock.systemDefaultZone();
    }
}
