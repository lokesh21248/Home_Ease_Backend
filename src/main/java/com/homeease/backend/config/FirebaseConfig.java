package com.homeease.backend.config;

import com.google.auth.oauth2.GoogleCredentials;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;

import jakarta.annotation.PostConstruct;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

@Configuration
public class FirebaseConfig {

    private static final Logger logger = LoggerFactory.getLogger(FirebaseConfig.class);

    @Value("${homeease.firebase.credentials-path:classpath:firebase-service-account.json}")
    private String credentialsPath;

    @Value("${homeease.firebase.credentials-json:}")
    private String credentialsJson;

    private final ResourceLoader resourceLoader;

    public FirebaseConfig(ResourceLoader resourceLoader) {
        this.resourceLoader = resourceLoader;
    }

    @PostConstruct
    public void initFirebase() {
        try {
            if (!FirebaseApp.getApps().isEmpty()) {
                return;
            }
            if (credentialsJson != null && !credentialsJson.isBlank()) {
                try (InputStream serviceAccount = openCredentialsJsonStream(credentialsJson)) {
                    initializeApp(serviceAccount);
                    logger.info("Firebase Admin SDK successfully initialized from environment JSON.");
                    return;
                }
            }
            Resource resource = resourceLoader.getResource(credentialsPath);
            if (resource.exists()) {
                try (InputStream serviceAccount = resource.getInputStream()) {
                    initializeApp(serviceAccount);
                    logger.info("Firebase Admin SDK successfully initialized.");
                }
            } else {
                logger.warn("Firebase service account credentials file not found at {}. Mobile Phone OTP & FCM will operate in mock verification mode.", credentialsPath);
            }
        } catch (Exception e) {
            logger.error("Failed to initialize Firebase Admin SDK: {}", e.getMessage());
        }
    }

    static InputStream openCredentialsJsonStream(String rawOrBase64) {
        String trimmed = rawOrBase64.trim();
        byte[] bytes = trimmed.startsWith("{")
                ? trimmed.getBytes(StandardCharsets.UTF_8)
                : Base64.getDecoder().decode(trimmed);
        return new ByteArrayInputStream(bytes);
    }

    private static void initializeApp(InputStream serviceAccount) throws Exception {
        FirebaseOptions options = FirebaseOptions.builder()
                .setCredentials(GoogleCredentials.fromStream(serviceAccount))
                .build();
        FirebaseApp.initializeApp(options);
    }
}
