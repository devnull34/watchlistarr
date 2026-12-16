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
RUN apk add --no-cache bash

COPY --from=build /app/target/universal/stage /app

COPY --chmod=755 docker/entrypoint.sh /app/entrypoint.sh
RUN sed -i 's/\r$//' /app/entrypoint.sh

# The app touches $HEALTHCHECK_FILE on startup and after every successful sync cycle. The container is unhealthy when
# the marker is older than HEALTHCHECK_MAX_AGE_MINUTES (keep this above plex.fullSyncInterval, default 19 minutes).
ENV HEALTHCHECK_FILE=/tmp/watchlistarr-healthy     HEALTHCHECK_MAX_AGE_MINUTES=60
EXPOSE 9090
HEALTHCHECK --interval=5m --timeout=10s --start-period=10m --retries=3   CMD [ -n "$(find "$HEALTHCHECK_FILE" -mmin -"$HEALTHCHECK_MAX_AGE_MINUTES" 2>/dev/null)" ] || exit 1

ENTRYPOINT ["/bin/bash", "/app/entrypoint.sh"]
