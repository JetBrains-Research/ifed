FROM gradle:jdk17 AS build
WORKDIR /workspace
COPY . .
RUN --mount=type=cache,target=/root/.gradle/caches,id=gradle-caches-aggregator \
    --mount=type=cache,target=/root/.gradle/wrapper,id=gradle-caches-aggregator \
    --mount=type=cache,target=/workspace/.gradle,id=gradle-caches-aggregator \
    gradle :aggregator:service:shadowJar --no-daemon

FROM eclipse-temurin:17-jre-jammy AS runtime
ENV PORT=8000
EXPOSE 8000
RUN apt-get update && apt-get install -y --no-install-recommends tini && rm -rf /var/lib/apt/lists/*
USER nobody
WORKDIR /app
COPY --from=build /workspace/aggregator/service/build/libs/*-all.jar /app/app.jar
ENTRYPOINT [ "/usr/bin/tini", "--" ]
CMD ["java", "-jar", "/app/app.jar"]