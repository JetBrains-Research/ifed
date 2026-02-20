FROM gradle:jdk17 AS build
WORKDIR /workspace
COPY . .
RUN --mount=type=cache,target=/root/.gradle/caches,id=gradle-caches-executor \
    --mount=type=cache,target=/root/.gradle/wrapper,id=gradle-caches-executor \
    --mount=type=cache,target=/workspace/.gradle,id=gradle-caches-executor \
    gradle :executor:server:shadowJar --no-daemon

FROM eclipse-temurin:21-jre-noble AS runtime
ENV PORT=8000
EXPOSE 8000
RUN apt-get update && apt-get install -y --no-install-recommends \
    tini util-linux gcc libc6-dev && \
    rm -rf /var/lib/apt/lists/*
USER nobody
WORKDIR /app
COPY --from=build /workspace/executor/server/build/libs/*-all.jar /app/app.jar
ENTRYPOINT [ "/usr/bin/tini", "--" ]
CMD ["java", "-jar", "/app/app.jar"]
