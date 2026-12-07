# Stage 1: Build executable JAR inside the container
FROM maven:3.9-eclipse-temurin-17-alpine AS build
WORKDIR /build

COPY pom.xml .
RUN mvn -B -DskipTests dependency:go-offline

COPY src ./src
RUN mvn -B -Dmaven.test.skip=true package

# Stage 2: Minimal Java 17 runtime
FROM eclipse-temurin:17-jre-alpine
WORKDIR /app

RUN addgroup -S homeease && adduser -S homeease -G homeease

COPY --from=build --chown=homeease:homeease /build/target/homeease-tracking-service-1.0.0-SNAPSHOT.jar app.jar

ENV SPRING_PROFILES_ACTIVE=prod

EXPOSE 8082

USER homeease

HEALTHCHECK --interval=30s --timeout=5s --start-period=45s --retries=3 \
  CMD sh -c 'wget -q --spider "http://127.0.0.1:${SERVER_PORT:-${PORT:-8082}}/api/v1/health" || exit 1'

ENTRYPOINT ["sh", "-c", "exec java -XX:+UseContainerSupport -XX:+UseSerialGC -XX:InitialRAMPercentage=15.0 -XX:MaxRAMPercentage=${JVM_MAX_RAM_PERCENTAGE:-50.0} -XX:MaxMetaspaceSize=${JVM_MAX_METASPACE:-80m} -XX:ReservedCodeCacheSize=24m -XX:MaxDirectMemorySize=16m -Xss256k -XX:+ExitOnOutOfMemoryError -Djava.security.egd=file:/dev/./urandom ${JAVA_OPTS:-} -jar app.jar"]
