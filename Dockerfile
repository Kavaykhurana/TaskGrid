# syntax=docker/dockerfile:1
FROM node:24-bookworm AS ui
WORKDIR /ui
COPY frontend/package*.json ./
RUN --mount=type=cache,target=/root/.npm npm ci
COPY frontend/ .
RUN npm run build

FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
COPY src/ src/
COPY --from=ui /ui/dist/ src/main/resources/static/
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp -Dmaven.test.skip=true package

FROM eclipse-temurin:21-jre AS runtime
WORKDIR /app
COPY --from=build /build/target/taskgrid.jar .
USER 10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "taskgrid.jar"]

# Isolated, ephemeral PostgreSQL for a free Render preview.
FROM postgres:16-bookworm AS preview
COPY --from=runtime /opt/java/openjdk /opt/java/openjdk
COPY --from=runtime /app/taskgrid.jar /app/taskgrid.jar
COPY preview.sh /app/preview.sh
USER postgres
EXPOSE 8080
ENTRYPOINT ["sh", "/app/preview.sh"]
