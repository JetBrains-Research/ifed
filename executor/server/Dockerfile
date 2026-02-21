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
WORKDIR /app
COPY --from=build /workspace/executor/server/build/libs/*-all.jar /app/app.jar
COPY executor/server/entrypoint.sh /app/entrypoint.sh
RUN chmod +x /app/entrypoint.sh
USER nobody
ENTRYPOINT [ "/usr/bin/tini", "--", "/app/entrypoint.sh" ]
CMD ["java", "-jar", "/app/app.jar"]
