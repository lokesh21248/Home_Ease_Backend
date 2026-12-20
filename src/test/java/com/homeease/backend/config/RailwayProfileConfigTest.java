package com.homeease.backend.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;

class RailwayProfileConfigTest {
    @Test
    void railwayRequiresPrivateRedisRatherThanLegacyFallback() {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("prod", "railway");
        env.setProperty("DB_HOST", "test.example.invalid");
        env.setProperty("spring.datasource.username", "test");
        env.setProperty("spring.datasource.password", "test-only");
        env.setProperty("homeease.jwt.secret", "isolated-test-secret-not-for-production-123");
        env.setProperty("REDIS_URL", "rediss://default:placeholder@legacy.upstash.io:6379");
        var check = new RequiredSecretsEnvironmentPostProcessor();
        assertThatThrownBy(() -> check.postProcessEnvironment(env, new SpringApplication()))
                .hasMessageContaining("private REDIS_URL");
        env.setProperty("REDIS_URL", "redis://default:placeholder@redis.railway.internal:6379");
        check.postProcessEnvironment(env, new SpringApplication());
    }

    @Test
    void deploymentProfilesPreservePortsAndReadiness() throws Exception {
        for (String path : new String[] {"src/main/resources/application-railway.yml",
                "homeease-tracking-service/src/main/resources/application-railway.yml"}) {
            String config = Files.readString(Path.of(path));
            assertThat(config).contains("port: ${PORT:", "include: health", "show-details: never");
        }
    }
}
