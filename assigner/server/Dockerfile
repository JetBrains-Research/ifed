FROM gradle:9.1.0-jdk17 AS build
WORKDIR /workspace
COPY . .
RUN --mount=type=cache,target=/root/.gradle/caches,id=gradle-caches-assigner \
    --mount=type=cache,target=/root/.gradle/wrapper,id=gradle-caches-assigner \
    --mount=type=cache,target=/workspace/.gradle,id=gradle-caches-assigner \
    ./gradlew :assigner:server:shadowJar --no-daemon

FROM eclipse-temurin:21-jre-noble AS runtime
ENV PORT=8000
EXPOSE 8000
RUN apt-get update && apt-get install -y --no-install-recommends tini && rm -rf /var/lib/apt/lists/*
USER nobody
WORKDIR /app
COPY --from=build /workspace/assigner/server/build/libs/*-all.jar /app/app.jar
ENTRYPOINT [ "/usr/bin/tini", "--" ]
CMD ["java", "-jar", "/app/app.jar"]
