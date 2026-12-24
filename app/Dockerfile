FROM eclipse-temurin:21.0.13.1_2-jdk-noble@sha256:43151467884a80872f6b3683c08969a8d07188ce3d0c357da52bb7e931c350c1 AS build
WORKDIR /workspace
COPY gradlew settings.gradle build.gradle gradle.lockfile ./
COPY gradle/wrapper/ gradle/wrapper/
COPY src/main/ src/main/
RUN chmod +x gradlew && ./gradlew --no-daemon bootJar

FROM eclipse-temurin:21.0.13.1_2-jre-noble@sha256:d8c4be3c3bfbb003cf84ce7ad32dd73533cee8f21bd8a0a1f9a38eaddcdfd443

# glibc 보안 취약점 패치 (CVE-2026-136270)
RUN apt-get update \
    && apt-get install -y --only-upgrade libc-bin libc6 locales \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app
COPY --from=build --chmod=0444 /workspace/build/libs/pickoff-app-*.jar /app/app.jar
USER 10001:10001
EXPOSE 8080 8081
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
