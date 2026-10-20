FROM gradle:9.1.0-jdk17 AS build
WORKDIR /workspace
COPY . .
RUN --mount=type=cache,id=gradle-assigner,target=/root/.gradle,sharing=locked \
    gradle -I script/release/assigner-inventory.init.gradle \
      :assigner:server:writeAssignerRuntimeInventory :assigner:server:shadowJar --no-daemon --no-configuration-cache && \
    python3 script/release/check_assigner_inventory.py && \
    python3 script/release/collect_assigner_embedded_notices.py --check

FROM eclipse-temurin:21-jre-noble AS runtime
ENV PORT=8000
EXPOSE 8000
RUN apt-get update && apt-get install -y --no-install-recommends tini && rm -rf /var/lib/apt/lists/*
USER nobody
WORKDIR /app
COPY --from=build /workspace/assigner/server/build/libs/*-all.jar /app/app.jar
COPY LICENSE /app/LICENSE
COPY assigner/server/THIRD_PARTY_NOTICES.txt /app/THIRD_PARTY_NOTICES.txt
COPY assigner/server/licenses/ /app/licenses/
ENTRYPOINT [ "/usr/bin/tini", "--" ]
CMD ["java", "-jar", "/app/app.jar"]
