# Build on JDK 25 (LTS) via public.ecr.aws (avoids Docker Hub rate limits); Scala 2.13.18 + sbt 1.13.2 officially support it
FROM public.ecr.aws/docker/library/eclipse-temurin:25-jdk-alpine AS build

ARG SBT_VERSION=1.13.2
RUN apk add --no-cache bash curl tar \
 && curl -fsSL "https://github.com/sbt/sbt/releases/download/v${SBT_VERSION}/sbt-${SBT_VERSION}.tgz" \
  | tar -xz -C /usr/local \
 && ln -s /usr/local/sbt/bin/sbt /usr/local/bin/sbt

WORKDIR /app

# Resolve dependencies in their own layer so source edits don't re-download them
COPY project ./project
COPY build.sbt ./
RUN sbt update

COPY src ./src
RUN sbt test stage && chmod a+rx /app/target/universal/stage/bin/*

FROM public.ecr.aws/docker/library/eclipse-temurin:25-jre-alpine

WORKDIR /app
RUN apk add --no-cache bash curl su-exec

COPY --from=build /app/target/universal/stage /app

COPY --chmod=755 docker/entrypoint.sh /app/entrypoint.sh
COPY --chmod=755 docker/healthcheck.sh /app/healthcheck.sh
RUN sed -i 's/\r$//' /app/entrypoint.sh /app/healthcheck.sh

# HTTP serves /metrics, /healthz and (with WEBUI_ENABLED=true) the Web UI; HTTPS is opt-in (WEBUI_HTTPS_ENABLED=true).
# /healthz is unauthenticated: 200 while sync cycles keep running (rejected Plex tokens are reported as "degraded", still
# 200), 503 once no cycle finished for 3 full-sync intervals. The app writes its active listeners to
# /tmp/watchlistarr-health-port, which the healthcheck probes (HTTP first, then HTTPS with -k). The start period covers
# the ~3 minute startup wait for Sonarr/Radarr. Set PUID/PGID to run as that user instead of root.
ENV HEALTHCHECK_FILE=/tmp/watchlistarr-healthy
EXPOSE 9090 9443
HEALTHCHECK --interval=1m --timeout=10s --start-period=4m --retries=3 CMD ["/app/healthcheck.sh"]

ENTRYPOINT ["/bin/bash", "/app/entrypoint.sh"]
