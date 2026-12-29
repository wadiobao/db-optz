package io.github.wadiobao.sqloptz.demo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Full-stack PostgreSQL + Spring Boot demo exercising {@code sql-optz} transparently across
 * Hibernate, Spring Data JPA, Native SQL, and raw JDBC.
 */
@SpringBootApplication
public class DemoApplication {

    public static void main(String[] args) {
        SpringApplication.run(DemoApplication.class, args);
    }
}
