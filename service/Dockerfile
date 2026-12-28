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
RUN --mount=type=cache,target=/root/.m2 mvn -q -B -Dmaven.test.skip=true package

FROM eclipse-temurin:21-jre-alpine
RUN adduser -D app
USER app
COPY --from=build /build/target/webhook-reliability-service-*.jar /app.jar
# Render's free plan has 512 MB. The rest of it is for threads, buffers and class data.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=60", "-jar", "/app.jar"]
