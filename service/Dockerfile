# Tests need Docker themselves, so they run before this build, not inside it.
FROM maven:3.9-eclipse-temurin-21-alpine AS build
WORKDIR /build
COPY pom.xml .
COPY src src
RUN --mount=type=cache,target=/root/.m2 mvn -q -B -Dmaven.test.skip=true package

FROM eclipse-temurin:21-jre-alpine
RUN adduser -D app
USER app
COPY --from=build /build/target/webhook-reliability-service-*.jar /app.jar
# Render's free plan has 512 MB. The rest of it is for threads, buffers and class data.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=60", "-jar", "/app.jar"]
