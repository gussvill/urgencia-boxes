FROM eclipse-temurin:21-jre-ubi10-minimal@sha256:2154870d112bfbc361a06abfa59dca0a3b82a7cc397f8998e170aef54be8ce81
WORKDIR /opt/urgency
COPY --chmod=0444 build/libs/*.jar service.jar
ENV SERVER_ADDRESS=0.0.0.0 SERVER_PORT=8081
USER 10001:10001
EXPOSE 8081
HEALTHCHECK --interval=10s --timeout=3s --start-period=30s --retries=9 \
    CMD ["curl", "-fsS", "--max-time", "2", "http://127.0.0.1:8081/actuator/health/readiness"]
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=50", "-XX:ActiveProcessorCount=2", "-XX:+ExitOnOutOfMemoryError", "-Djava.io.tmpdir=/tmp", "-jar", "service.jar"]
