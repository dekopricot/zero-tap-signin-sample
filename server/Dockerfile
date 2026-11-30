FROM gradle:8.14.3-jdk21 AS build
WORKDIR /src
COPY . .
RUN gradle installDist --no-daemon

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/build/install/zero-tap-signin-stub /app
ENV PORT=8080
EXPOSE 8080
ENTRYPOINT ["/app/bin/zero-tap-signin-stub"]
