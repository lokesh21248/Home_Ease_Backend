# Stage 1: Build executable Spring Boot JAR inside the container (works on clean Git checkouts)
FROM maven:3.9-eclipse-temurin-17-alpine AS build
WORKDIR /build

COPY pom.xml .
RUN mvn -B -DskipTests dependency:go-offline

COPY src ./src
RUN mvn -B -Dmaven.test.skip=true package

# Stage 2: Minimal Java 17 runtime tuned for container limits (including 256 MB free tier)
FROM eclipse-temurin:17-jre-alpine
WORKDIR /app

ADD --chmod=644 https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/download/v2.11.0/opentelemetry-javaagent.jar /app/opentelemetry-javaagent.jar

RUN addgroup -S homeease && adduser -S homeease -G homeease

COPY --from=build --chown=homeease:homeease /build/target/homeease-backend-1.0.0-SNAPSHOT.jar app.jar

ENV SPRING_PROFILES_ACTIVE=prod

EXPOSE 8080

USER homeease

HEALTHCHECK --interval=30s --timeout=5s --start-period=120s --retries=3 \
  CMD sh -c 'wget -q --spider "http://127.0.0.1:${SERVER_PORT:-${PORT:-8080}}/api/v1/health" || exit 1'

ENTRYPOINT ["sh", "-c", "exec java -javaagent:/app/opentelemetry-javaagent.jar -XX:+UseContainerSupport -XX:+UseSerialGC -XX:InitialRAMPercentage=15.0 -XX:MaxRAMPercentage=${JVM_MAX_RAM_PERCENTAGE:-45.0} -XX:MaxMetaspaceSize=${JVM_MAX_METASPACE:-192m} -XX:ReservedCodeCacheSize=${JVM_CODE_CACHE:-48m} -XX:MaxDirectMemorySize=${JVM_DIRECT_MEMORY:-32m} -Xss256k -XX:+ExitOnOutOfMemoryError -Djava.security.egd=file:/dev/./urandom ${JAVA_OPTS:-} -jar app.jar"]
