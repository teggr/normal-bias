FROM eclipse-temurin:21-jre-jammy

RUN apt-get update && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 normalbias \
    && useradd --uid 10001 --gid normalbias --no-create-home --shell /usr/sbin/nologin normalbias \
    && mkdir -p /app/web /var/lib/normal-bias \
    && chown normalbias:normalbias /var/lib/normal-bias

WORKDIR /app
COPY target/container/api.jar /app/api.jar
COPY target/container/uploader.jar /app/uploader.jar
COPY target/container/web/ /app/web/

ENV SERVER_ADDRESS=0.0.0.0 \
    SERVER_PORT=8080 \
    NORMALBIAS_DATA_DIR=/var/lib/normal-bias \
    NORMALBIAS_AUTH_MODE=required \
    NORMALBIAS_AUTH_REQUIRE_HTTPS=false \
    SPRING_WEB_RESOURCES_STATIC_LOCATIONS=file:/app/web/

USER 10001:10001
EXPOSE 8080
HEALTHCHECK --interval=10s --timeout=5s --start-period=60s --retries=6 \
    CMD curl --fail --silent --max-time 4 http://127.0.0.1:8080/up || exit 1
ENTRYPOINT ["java", "-jar", "/app/api.jar"]
