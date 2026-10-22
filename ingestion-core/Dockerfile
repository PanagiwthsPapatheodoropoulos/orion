# syntax=docker/dockerfile:1
FROM maven:3.9-eclipse-temurin-21-alpine AS builder
WORKDIR /build
COPY pom.xml .
# dependencies first: editing source no longer re-downloads them
RUN --mount=type=cache,target=/root/.m2 mvn -B -q dependency:go-offline
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 mvn -B -DskipTests package

FROM eclipse-temurin:24-jre-alpine
WORKDIR /app
# numeric UID: the Kubernetes runAsNonRoot check cannot verify a user name
RUN apk add --no-cache gcompat && \
    addgroup -S -g 10001 orion && adduser -S -u 10001 -G orion orion
COPY --from=builder /build/target/ingestion-core-*.jar /app/app.jar
COPY entrypoint.sh /app/entrypoint.sh
# a CRLF entrypoint (Windows checkout) dies with "not found"
RUN sed -i 's/\r$//' /app/entrypoint.sh && chmod +x /app/entrypoint.sh && chown -R 10001:10001 /app
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
USER 10001
EXPOSE 8080
ENTRYPOINT ["/app/entrypoint.sh"]
