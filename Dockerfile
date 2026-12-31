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

# Compose targets runtime. Train a shared class archive only for the Render image.
FROM eclipse-temurin:21-jre AS render
WORKDIR /app
RUN --mount=type=bind,from=build,source=/build/target/taskgrid.jar,target=/tmp/taskgrid.jar java -Djarmode=tools -jar /tmp/taskgrid.jar extract --destination /app/extracted
WORKDIR /app/extracted
RUN java -Xmx250m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:ArchiveClassesAtExit=app.jsa \
    -Dspring.context.exit=onRefresh -jar taskgrid.jar --spring.profiles.active=render \
    --GRID_SECRET=$(head -c 32 /dev/urandom | base64) \
    --spring.datasource.url=jdbc:postgresql://localhost:1/training \
    --spring.flyway.enabled=false --spring.jpa.hibernate.ddl-auto=none \
    --spring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access=false \
    --spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect && test -s app.jsa

USER 10001
EXPOSE 8080
ENTRYPOINT ["java", "-XX:TieredStopAtLevel=1", "-XX:SharedArchiveFile=app.jsa", "-jar", "taskgrid.jar", "--spring.profiles.active=render"]
