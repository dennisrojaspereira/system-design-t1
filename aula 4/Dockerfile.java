# syntax=docker/dockerfile:1
# Imagem dos dois executáveis Java (backend e fake-psp). MODULE escolhe qual.
FROM gradle:8.14.3-jdk21 AS build
ARG MODULE
ENV GRADLE_USER_HOME=/cache/gradle
WORKDIR /src
COPY settings.gradle build.gradle gradle.properties ./
COPY backend/build.gradle backend/build.gradle
COPY fake-psp/build.gradle fake-psp/build.gradle
RUN --mount=type=cache,target=/cache/gradle gradle :${MODULE}:dependencies --no-daemon -q > /dev/null
COPY ${MODULE}/src ${MODULE}/src
RUN --mount=type=cache,target=/cache/gradle gradle :${MODULE}:bootJar -x test --no-daemon -q \
 && cp ${MODULE}/build/libs/*.jar /app.jar

FROM eclipse-temurin:21-jre-alpine
RUN addgroup -S app && adduser -S app -G app
WORKDIR /app
COPY --from=build /app.jar /app/app.jar
USER app
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=70 -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Xss512k"
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
