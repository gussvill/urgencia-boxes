FROM eclipse-temurin:21-jre-noble@sha256:c862c5db428391582017756c09c9940070d33932830a4f6cc37ac2785077b52e
WORKDIR /opt/urgency
COPY --chmod=0444 build/libs/*.jar service.jar
ENV SERVER_ADDRESS=0.0.0.0 SERVER_PORT=8082
USER 10001:10001
EXPOSE 8082
HEALTHCHECK --interval=10s --timeout=3s --start-period=30s --retries=9 \
    CMD ["curl", "-fsS", "--max-time", "2", "http://127.0.0.1:8082/actuator/health/readiness"]
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=50", "-XX:ActiveProcessorCount=2", "-XX:+ExitOnOutOfMemoryError", "-Djava.io.tmpdir=/tmp", "-jar", "service.jar"]
