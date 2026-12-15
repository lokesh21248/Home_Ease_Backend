package com.homeease.backend.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.homeease.backend.controller.TrackingController;
import com.homeease.backend.routing.BookingRouteService;
import com.homeease.backend.security.JwtService;
import com.homeease.backend.service.GeoService;
import com.homeease.backend.service.TrackingService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * Verifies Northflank / container build readiness, secret exclusions in .dockerignore,
 * graceful shutdown & port fallback YAML properties, and single-container tracking route fallback.
 */
class DockerAndPaaSConfigTest {

    @Test
    void all_dockerfiles_use_multistage_java17_maven_build_and_hardened_runtime() throws IOException {
        List<String> dockerfiles = List.of(
                "Dockerfile",
                "homeease-tracking-service/Dockerfile",
                "homeease-dispatch-service/Dockerfile",
                "homeease-notification-service/Dockerfile");

        for (String relativePath : dockerfiles) {
            String content = Files.readString(Path.of(relativePath));
            assertThat(content).as(relativePath)
                    .contains("FROM maven:3.9-eclipse-temurin-17-alpine AS build")
                    .contains("FROM eclipse-temurin:17-jre-alpine")
                    .contains("COPY pom.xml .")
                    .contains("COPY src ./src")
                    .contains("COPY --from=build")
                    .contains("SPRING_PROFILES_ACTIVE=prod")
                    .contains("USER homeease")
                    .contains("HEALTHCHECK")
                    .contains("-XX:+UseContainerSupport")
                    .contains("-XX:+UseSerialGC")
                    .contains("-XX:MaxRAMPercentage=")
                    .contains("-Xss256k")
                    .contains("-XX:+ExitOnOutOfMemoryError");
        }
        assertThat(Files.readString(Path.of("Dockerfile")))
                .contains("-XX:MaxMetaspaceSize=${JVM_MAX_METASPACE:-192m}");
    }

    @Test
    void dockerignore_files_exclude_secrets_and_local_target_artifacts() throws IOException {
        List<String> ignoreFiles = List.of(
                ".dockerignore",
                "homeease-tracking-service/.dockerignore",
                "homeease-dispatch-service/.dockerignore",
                "homeease-notification-service/.dockerignore");

        for (String relativePath : ignoreFiles) {
            String content = Files.readString(Path.of(relativePath));
            assertThat(content).as(relativePath)
                    .contains("target")
                    .contains(".env")
                    .contains("*.pem")
                    .contains("*.key")
                    .contains("*service-account*.json")
                    .contains("credentials*.json");
        }

        String rootIgnore = Files.readString(Path.of(".dockerignore"));
        assertThat(rootIgnore)
                .contains("src/main/resources/firebase-service-account.json")
                .contains("src/main/resources/application-local.*");
    }

    @Test
    void application_configs_support_graceful_shutdown_and_paas_port() throws IOException {
        String coreYml = Files.readString(Path.of("src/main/resources/application.yml"));
        assertThat(coreYml)
                .contains("port: ${PORT:${SERVER_PORT:8080}}")
                .contains("shutdown: graceful")
                .contains("timeout-per-shutdown-phase:")
                .contains("credentials-json: ${FIREBASE_CREDENTIALS_JSON:}");

        String prodYml = Files.readString(Path.of("src/main/resources/application-prod.yml"));
        assertThat(prodYml).contains("port: ${SERVER_PORT:${PORT:8080}}");

        for (String svc : List.of("homeease-tracking-service", "homeease-dispatch-service", "homeease-notification-service")) {
            String yml = Files.readString(Path.of(svc, "src/main/resources/application.yml"));
            assertThat(yml).as(svc)
                    .contains("port: ${PORT:${SERVER_PORT:")
                    .contains("shutdown: graceful")
                    .contains("timeout-per-shutdown-phase:");
        }
    }

    @Test
    void firebase_config_decodes_raw_and_base64_json_without_failing_when_absent() throws Exception {
        String sampleJson = "{\"type\":\"service_account\",\"project_id\":\"test\"}";
        assertThat(new String(
                FirebaseConfig.openCredentialsJsonStream(sampleJson).readAllBytes(),
                StandardCharsets.UTF_8)).isEqualTo(sampleJson);

        String base64Json = Base64.getEncoder().encodeToString(sampleJson.getBytes(StandardCharsets.UTF_8));
        assertThat(new String(
                FirebaseConfig.openCredentialsJsonStream(base64Json).readAllBytes(),
                StandardCharsets.UTF_8)).isEqualTo(sampleJson);

        FirebaseConfig cfg = new FirebaseConfig(new DefaultResourceLoader());
        ReflectionTestUtils.setField(cfg, "credentialsPath", "classpath:does-not-exist.json");
        ReflectionTestUtils.setField(cfg, "credentialsJson", "");
        cfg.initFirebase();
    }

    @Test
    void tracking_controller_serves_coordinate_route_for_single_container_deployment() throws Exception {
        GeoService geoService = mock(GeoService.class);
        when(geoService.getDirections(17.4485, 78.3748, 17.4585, 78.3848))
                .thenReturn(Map.of("found", true, "provider", "google_routes_v2", "distanceMeters", 1800));

        TrackingController controller = new TrackingController(
                mock(TrackingService.class),
                mock(JwtService.class),
                mock(BookingRouteService.class));
        ReflectionTestUtils.setField(controller, "geoService", geoService);

        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();

        mvc.perform(get("/api/v1/tracking/route")
                        .param("startLat", "17.4485")
                        .param("startLng", "78.3748")
                        .param("destLat", "17.4585")
                        .param("destLng", "78.3848"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.found").value(true))
                .andExpect(jsonPath("$.distanceMeters").value(1800));

        mvc.perform(post("/api/v1/tracking/directions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"startLat\":17.4485,\"startLng\":78.3748,\"destLat\":17.4585,\"destLng\":78.3848}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.found").value(true));

        mvc.perform(get("/api/v1/tracking/route")
                        .param("startLat", "95.0")
                        .param("startLng", "78.3748")
                        .param("destLat", "17.4585")
                        .param("destLng", "78.3848"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.found").value(false));

        verify(geoService, org.mockito.Mockito.times(2)).getDirections(17.4485, 78.3748, 17.4585, 78.3848);
    }

    @Test
    void deploy_workflow_supports_docker_compose_preflight_and_health_checks() throws IOException {
        String deployYml = Files.readString(Path.of(".github/workflows/deploy.yml"));
        assertThat(deployYml)
                .contains("compose build backend")
                .contains("compose build tracking-service")
                .contains("compose up -d --remove-orphans redis backend tracking-service")
                .contains("http://127.0.0.1:8080/api/v1/health")
                .contains("http://127.0.0.1:8082/api/v1/health")
                .contains("JWT_SECRET")
                .doesNotContain("certbot")
                .doesNotContain("nginx.conf")
                .contains("sudo nginx -t");

        String composeYml = Files.readString(Path.of("docker-compose.yml"));
        assertThat(composeYml)
                .doesNotContainPattern("(?m)[\"\\s-]80:80\\b")
                .doesNotContainPattern("(?m)[\"\\s-]443:443\\b");

        String installSingle = Files.readString(Path.of("deploy/install-single-ec2.sh"));
        assertThat(installSingle).contains("OVERWRITE_NGINX:-false");
    }
}
