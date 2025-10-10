FROM gradle:jdk17 AS build
WORKDIR /workspace
COPY . .
RUN --mount=type=cache,target=/root/.gradle/caches,id=gradle-caches-testenv \
    --mount=type=cache,target=/root/.gradle/wrapper,id=gradle-caches-testenv \
    --mount=type=cache,target=/workspace/.gradle,id=gradle-caches-testenv \
    gradle :testenv:shadowJar --no-daemon

FROM eclipse-temurin:17-jre-jammy AS runtime
WORKDIR /app
COPY --from=build /workspace/testenv/build/libs/*-all.jar /app/app.jar
ENTRYPOINT ["java", "-jar", "/app/app.jar"]