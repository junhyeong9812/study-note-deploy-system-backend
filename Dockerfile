# 빌드 — gradle wrapper가 배포판을 받아 bootJar 생성
FROM eclipse-temurin:21-jdk AS build
WORKDIR /build
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle ./gradle
RUN ./gradlew --no-daemon dependencies > /dev/null 2>&1 || true   # 의존성 레이어 캐시
COPY src ./src
RUN ./gradlew --no-daemon bootJar

# 테스트 — 배포 전에 ci-cd agent 가 `docker build --target test` 로 실행한다 (실패하면 배포 안 함)
FROM build AS test
# 실제 git 으로 도는 테스트가 건너뛰어지지 않게 git 을 둔다(느린 원격을 만드는 perl 은 기반 이미지에 있다)
RUN apt-get update && apt-get install -y --no-install-recommends git && rm -rf /var/lib/apt/lists/*
RUN ./gradlew --no-daemon test

# 실행
FROM eclipse-temurin:21-jre
WORKDIR /app
RUN apt-get update && apt-get install -y --no-install-recommends curl git && rm -rf /var/lib/apt/lists/*
COPY --from=build /build/build/libs/*.jar app.jar
EXPOSE 8090
# 힙이 바닥나면 느린 채로 살아 있지 않고 끝난다 — compose 의 restart 가 다시 띄운다. 이 단계에만 두어 빌드 · 시험의 JVM 은 그대로다
CMD ["java", "-Xmx2g", "-XX:+ExitOnOutOfMemoryError", "-jar", "app.jar"]
