FROM gradle:9.1.0-jdk17 AS build
WORKDIR /workspace
COPY . .
RUN --mount=type=cache,target=/root/.gradle/caches,id=gradle-caches-auth-apikey \
    --mount=type=cache,target=/root/.gradle/wrapper,id=gradle-caches-auth-apikey \
    --mount=type=cache,target=/workspace/.gradle,id=gradle-caches-auth-apikey \
    ./gradlew :auth:apikey:shadowJar --no-daemon

FROM eclipse-temurin:21-jre-noble AS runtime
ENV PORT=4183
EXPOSE 4183
RUN apt-get update && apt-get install -y --no-install-recommends tini && rm -rf /var/lib/apt/lists/*
USER nobody
WORKDIR /app
COPY --from=build /workspace/auth/apikey/build/libs/*-all.jar /app/app.jar
ENTRYPOINT [ "/usr/bin/tini", "--" ]
CMD ["java", "-jar", "/app/app.jar"]
