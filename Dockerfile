FROM maven:3.10.3-eclipse-temurin-25@sha256:76d19431f9ac48f100fc7b0ba10590c643816dfbe302edc8edeca954c4772cbd AS maven

# sherpa の版だけを取り出す。ほかの依存の版が変わっても、ネイティブビルドの層のキャッシュを保つため
FROM maven AS sherpa-version
COPY pom.xml .
RUN sed -n 's:.*<sherpa.version>\(.*\)</sherpa.version>.*:\1:p' pom.xml > /sherpa-version

FROM maven AS build
WORKDIR /src
RUN apt-get update && apt-get install -y --no-install-recommends \
    build-essential cmake git \
    && rm -rf /var/lib/apt/lists/*
COPY scripts/install-sherpa.sh scripts/install-sherpa.sh
COPY patches/sherpa-confidence.patch patches/sherpa-confidence.patch
COPY --from=sherpa-version /sherpa-version .
RUN SHERPA_VERSION="$(cat sherpa-version)" scripts/install-sherpa.sh
COPY pom.xml .
COPY app/pom.xml app/pom.xml
RUN mvn -q -B -pl app -am dependency:go-offline
COPY app/src app/src
RUN mvn -q -B -pl app -am package -DskipTests

FROM eclipse-temurin:25.0.5.1_2-jre@sha256:daac5882d913911e9e6a8636545b89fa774963a97a2f18f57825d288246ff15a
ARG APPLICATION_VERSION=0.0.0
ARG GIT_REVISION=unknown
COPY --from=build /src/app/target/koemoji.jar /app/koemoji.jar
LABEL org.opencontainers.image.version=$APPLICATION_VERSION \
      org.opencontainers.image.revision=$GIT_REVISION
# モデルは初回起動時に /data/models へダウンロードされる (/data ボリュームで永続化される)
ENV MODELS_DIR=/data/models VAD_MODEL=/data/models/silero_vad.onnx AUDIO_DIR=/data/audio QUEUE_DB=/data/queue.db
HEALTHCHECK --interval=30s --timeout=10s --start-period=180s --retries=3 \
  CMD ["java","-cp","/app/koemoji.jar","koemoji.HealthCheck"]
ENTRYPOINT ["java","-XX:+ExitOnOutOfMemoryError","--enable-native-access=ALL-UNNAMED","-jar","/app/koemoji.jar"]
