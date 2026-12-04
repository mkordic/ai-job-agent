FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY . .
RUN ./gradlew --no-daemon installDist

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/build/install/job-agent-backend/ ./
USER 10001:10001
ENTRYPOINT ["/app/bin/job-agent-backend"]
