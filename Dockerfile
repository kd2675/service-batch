FROM gradle:8.7-jdk21 AS builder
WORKDIR /build

# 🔥 더 세밀한 의존성 캐싱 (서브프로젝트별)
COPY build.gradle settings.gradle /build/
COPY common-core/build.gradle /build/common-core/
COPY common-database/build.gradle /build/common-database/
COPY common-log/build.gradle /build/common-log/
COPY service-batch/build.gradle /build/service-batch/
RUN gradle :service-batch:dependencies --no-daemon

# 🎯 필요한 소스만 복사 (전체 대신)
COPY common-core/ /build/common-core/
COPY common-database/ /build/common-database/
COPY common-log/ /build/common-log/
COPY service-batch/src/ /build/service-batch/src/

# 빌드 (기존과 동일)
RUN set -eu; \
    gradle :service-batch:clean :service-batch:build --no-daemon --parallel; \
    artifact="$(find /build/service-batch/build/libs -maxdepth 1 -type f -name '*.jar' ! -name '*-plain.jar' -print)"; \
    test -f "$artifact"; \
    cp "$artifact" /build/service-batch.jar

FROM eclipse-temurin:21-jdk-jammy AS runtime
WORKDIR /app

RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        ca-certificates curl unzip fonts-liberation \
        libasound2 libatk-bridge2.0-0 libatk1.0-0 libatspi2.0-0 \
        libcairo2 libcups2 libdbus-1-3 libdrm2 libgbm1 libgtk-3-0 \
        libnspr4 libnss3 libpango-1.0-0 libx11-xcb1 libxcomposite1 \
        libxdamage1 libxfixes3 libxkbcommon0 libxrandr2 libxshmfence1 libxss1 \
    && rm -rf /var/lib/apt/lists/*

# Chrome for Testing ships a matching browser and driver from the same release.
ARG CHROME_VERSION=158.0.8127.107
RUN set -eu; \
    test "$(dpkg --print-architecture)" = amd64; \
    base_url="https://storage.googleapis.com/chrome-for-testing-public/${CHROME_VERSION}/linux64"; \
    curl -fsSL --retry 3 --retry-all-errors --connect-timeout 10 --max-time 180 "$base_url/chrome-linux64.zip" -o /tmp/chrome.zip; \
    curl -fsSL --retry 3 --retry-all-errors --connect-timeout 10 --max-time 180 "$base_url/chromedriver-linux64.zip" -o /tmp/chromedriver.zip; \
    unzip -q /tmp/chrome.zip -d /opt; \
    unzip -q /tmp/chromedriver.zip -d /tmp; \
    ln -s /opt/chrome-linux64/chrome /usr/bin/google-chrome; \
    install -m 0755 /tmp/chromedriver-linux64/chromedriver /usr/local/bin/chromedriver; \
    ln -s /usr/local/bin/chromedriver /app/chromedriver; \
    test "$(google-chrome --version | awk '{print $NF}')" = "$CHROME_VERSION"; \
    test "$(chromedriver --version | awk '{print $2}')" = "$CHROME_VERSION"; \
    rm -rf /tmp/chrome.zip /tmp/chromedriver.zip /tmp/chromedriver-linux64

FROM runtime
COPY --from=builder /build/service-batch.jar ./app.jar
ENV USE_PROFILE=dev

ENTRYPOINT ["java", "-Dwebdriver.chrome.driver=/usr/local/bin/chromedriver", "-Dspring.profiles.active=${USE_PROFILE}", "-jar", "/app/app.jar"]
