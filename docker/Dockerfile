# Build on JDK 25 (LTS); Scala 2.13.18 + sbt 1.13.2 officially support it
FROM sbtscala/scala-sbt:eclipse-temurin-25.0.5.1_2_1.13.2_2.13.18 AS build

USER root
WORKDIR /app

# Resolve dependencies in their own layer so source edits don't re-download them
COPY project ./project
COPY build.sbt ./
RUN sbt update

COPY src ./src
RUN sbt test stage && chmod a+rx /app/target/universal/stage/bin/*

FROM eclipse-temurin:25-jre-alpine

WORKDIR /app
RUN apk add --no-cache bash

COPY --from=build /app/target/universal/stage /app

COPY --chmod=755 docker/entrypoint.sh /app/entrypoint.sh
RUN sed -i 's/\r$//' /app/entrypoint.sh

ENTRYPOINT ["/bin/bash", "/app/entrypoint.sh"]
