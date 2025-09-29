# ifed

Sample HTTP server using Ktor with optional Google Cloud Pub/Sub integration.

This project uses [Gradle](https://gradle.org/).
To build and run the application, use the Gradle tool window or run it directly from the terminal:

- Build and run: `./gradlew :aggregator:run`
- Build only: `./gradlew build`
- Checks: `./gradlew check`
- Clean: `./gradlew clean`

Server defaults:
- Binds to port 8080 by default. You can change it via `PORT` env var.
- Endpoints:
  - `GET /` -> plain text greeting
  - `GET /ping` -> JSON `{ "ok": true }`
  - `GET /time` -> JSON with current ISO time

Examples:
- `curl http://localhost:8080/`
- `curl http://localhost:8080/ping`
- `curl http://localhost:8080/time`

Notes:
- This project uses a version catalog (see `gradle/libs.versions.toml`) to declare and version dependencies.
- Shared build logic lives in a convention plugin under `buildSrc`.

Pub/Sub (optional):
- Set environment variables to enable on startup:
  - GCP_PROJECT or PUBSUB_PROJECT_ID
  - PUBSUB_TOPIC_ID (to publish)
  - PUBSUB_SUBSCRIPTION_ID (to subscribe)
  - PUBSUB_EMULATOR_HOST (if using the local emulator)
- On startup, if variables are present, the app will start a subscriber and publish a sample AggregationRequest to the topic.