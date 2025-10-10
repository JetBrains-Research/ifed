FROM gradle:jdk17 AS build
WORKDIR /workspace
COPY . .
RUN --mount=type=cache,target=/root/.gradle/caches,id=gradle-caches-aggregator \
    --mount=type=cache,target=/root/.gradle/wrapper,id=gradle-caches-aggregator \
    --mount=type=cache,target=/workspace/.gradle,id=gradle-caches-aggregator \
    gradle :aggregator:service:shadowJar --no-daemon

FROM eclipse-temurin:17-jre-jammy AS runtime
WORKDIR /app
COPY --from=build /workspace/aggregator/service/build/libs/*-all.jar /app/app.jar
ENTRYPOINT ["java", "-jar", "/app/app.jar"]