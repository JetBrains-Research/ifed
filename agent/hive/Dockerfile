FROM gradle:jdk17 AS build
WORKDIR /workspace
COPY . .
RUN --mount=type=cache,target=/root/.gradle/caches,id=gradle-caches-testenv \
    --mount=type=cache,target=/root/.gradle/wrapper,id=gradle-caches-testenv \
    --mount=type=cache,target=/workspace/.gradle,id=gradle-caches-testenv \
    gradle :agent:hive:shadowJar --no-daemon

FROM eclipse-temurin:17-jre-jammy AS runtime
WORKDIR /app
COPY --from=build /workspace/agent/hive/build/libs/*-all.jar /app/app.jar
ARG AGENT_PATH="./agent"
ARG AGENT_VERSION="0.0.14"
RUN java -jar /app/app.jar prepare ${AGENT_VERSION} ${AGENT_PATH}

ENTRYPOINT ["java", "-jar", "/app/app.jar", "start", "${AGENT_PATH}"]