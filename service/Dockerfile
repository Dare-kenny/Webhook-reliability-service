# Build from the project's root folder, because the dashboard goes inside the service:
#   docker build -f service/Dockerfile .
FROM node:24-alpine AS dashboard
WORKDIR /build/dashboard
COPY dashboard/package.json dashboard/package-lock.json ./
RUN npm ci
COPY dashboard .
RUN npm run build

# Tests need Docker themselves, so they run before this build, not inside it.
FROM maven:3.9-eclipse-temurin-21-alpine AS build
WORKDIR /build
COPY service/pom.xml .
COPY service/src src
COPY --from=dashboard /build/service/src/main/resources/static src/main/resources/static
RUN --mount=type=cache,target=/root/.m2 mvn -q -B -Dmaven.test.skip=true package \
    && cp target/webhook-reliability-service-*.jar app.jar \
    && java -Djarmode=tools -jar app.jar extract --destination /app

FROM eclipse-temurin:21-jre-alpine
RUN adduser -D app
COPY --from=build /app /app
# Starts the service once, without a database, and saves the loaded classes. This makes later starts much
# faster, which matters on Render's slow processor. The values here are only for this one start.
RUN INGEST_TOKEN=only-for-this-build INGEST_KEY_SECRET=only-for-this-build \
    SECRETS_KEY=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA= SPRING_FLYWAY_ENABLED=false \
    java -XX:ArchiveClassesAtExit=/app/classes.jsa -Dspring.context.exit=onRefresh -jar /app/app.jar
USER app
# TieredStopAtLevel=1 uses only Java's quick compiler, which halves the start on a slow processor.
# Render's free plan has 512 MB. The other 40% is for threads, buffers and class data.
ENTRYPOINT ["java", "-XX:SharedArchiveFile=/app/classes.jsa", "-XX:TieredStopAtLevel=1", "-XX:MaxRAMPercentage=60", "-jar", "/app/app.jar"]
