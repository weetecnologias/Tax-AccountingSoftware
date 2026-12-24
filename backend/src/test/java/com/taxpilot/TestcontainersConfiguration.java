package com.taxpilot;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    /** Cheap hashing keeps the suite fast; production uses strength 12 (SecurityConfig). */
    @Bean
    @org.springframework.context.annotation.Primary
    org.springframework.security.crypto.password.PasswordEncoder testPasswordEncoder() {
        return new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder(4);
    }

    @Bean
    @ServiceConnection
    PostgreSQLContainer postgres() {
        return new PostgreSQLContainer(DockerImageName.parse("postgres:17.6-alpine"));
    }
}
