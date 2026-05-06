FROM gradle:jdk17 AS build
WORKDIR /workspace
COPY . .
RUN --mount=type=cache,target=/root/.gradle/caches,id=gradle-caches-auth-agent \
    --mount=type=cache,target=/root/.gradle/wrapper,id=gradle-caches-auth-agent \
    --mount=type=cache,target=/workspace/.gradle,id=gradle-caches-auth-agent \
    gradle :auth:agent:shadowJar --no-daemon

FROM eclipse-temurin:21-jre-noble AS runtime
ENV PORT=4184
EXPOSE 4184
RUN apt-get update && apt-get install -y --no-install-recommends tini && rm -rf /var/lib/apt/lists/*
USER nobody
WORKDIR /app
COPY --from=build /workspace/auth/agent/build/libs/*-all.jar /app/app.jar
ENTRYPOINT [ "/usr/bin/tini", "--" ]
CMD ["java", "-jar", "/app/app.jar"]
