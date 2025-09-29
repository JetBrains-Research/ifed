# IFED Services 

This is a platform for federated computations.

## Development
### Build
- Build and run: `./gradlew :aggregator:run`
- Build only: `./gradlew build`
- Checks: `./gradlew check`
- Clean: `./gradlew clean`

### Conventions
- All the topics MUST start with `TOPIC_<service_name>` prefix. It allows to create them uniformly in docker compose.
- All subscription names MUST be created on top of the topic name: `TOPIC_<service_name>_sub`
- All the services MUST have environment configuration in form of the files `config.{env-type}.env`, where `env-type` is
one of the following: `dev`, `test`, `prod`.
- Dockerfiles are placed inside a project folder.
- Always expose a range of ports in docker compose for each service. Every service has 
its own port range. For details see `docker-compose.yml`.

## Local testing
1. Go to docker folder: `cd docker`
2. Run: `docker-compose up`
