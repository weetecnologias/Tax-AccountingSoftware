# TaxPilot server with Tesseract for reading scanned pictures. Tests run in CI, not here.
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -B -q dependency:go-offline -DskipTests
COPY src src
RUN mvn -B -q package -Dmaven.test.skip=true && mv target/taxpilot-backend-*.jar app.jar

FROM eclipse-temurin:21-jre-noble
RUN apt-get update && apt-get install -y --no-install-recommends tesseract-ocr curl && rm -rf /var/lib/apt/lists/* \
 && useradd --system --uid 10001 --home /app taxpilot && mkdir -p /data/documents && chown taxpilot /data/documents
WORKDIR /app
COPY --from=build /src/app.jar .
USER 10001
ENV TAXPILOT_OCR_COMMAND="tesseract stdin stdout" TAXPILOT_STORAGE_PATH=/data/documents
VOLUME /data/documents
EXPOSE 8080
HEALTHCHECK --interval=15s --timeout=5s --start-period=60s --retries=5 CMD curl -fsS http://127.0.0.1:8080/actuator/health || exit 1
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=70", "-jar", "app.jar"]
