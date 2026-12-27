# Stage 1: compile, run the unit tests, and build one runnable jar.
# UploadIntegrationTest is skipped here because it only runs when TEST_DB_URL is set.
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
# Download dependencies in their own layer, so editing Java code does not re-download them.
RUN mvn -B -q dependency:go-offline
COPY src src
RUN mvn -B -q package

# Stage 2: only a Java runtime and the jar. No Maven, no source code.
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /build/target/youtube-upload.jar /app/youtube-upload.jar
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/youtube-upload.jar"]
