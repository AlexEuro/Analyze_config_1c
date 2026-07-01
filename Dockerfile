# syntax=docker/dockerfile:1.7

FROM rust:1.91-bookworm AS rust
WORKDIR /ws
COPY vendor/bsl-analyzer/ /ws/vendor/bsl-analyzer/
COPY metavision-parser/ /ws/metavision-parser/
WORKDIR /ws/metavision-parser
RUN --mount=type=cache,target=/usr/local/cargo/registry \
    cargo fetch
RUN --mount=type=cache,target=/usr/local/cargo/registry \
    --mount=type=cache,target=/ws/metavision-parser/target-real \
    CARGO_TARGET_DIR=/ws/metavision-parser/target-real cargo build --release --features full \
    && cp /ws/metavision-parser/target-real/release/metavision-parser /ws/metavision-parser/metavision-parser

FROM rust:1.91-bookworm AS rust-mcp
WORKDIR /ws
COPY vendor/bsl-analyzer/ /ws/vendor/bsl-analyzer/
COPY metavision-mcp/ /ws/metavision-mcp/
WORKDIR /ws/metavision-mcp
RUN --mount=type=cache,target=/usr/local/cargo/registry \
    cargo fetch
RUN --mount=type=cache,target=/usr/local/cargo/registry \
    --mount=type=cache,target=/ws/metavision-mcp/target-real \
    CARGO_TARGET_DIR=/ws/metavision-mcp/target-real cargo build --release \
    && cp /ws/metavision-mcp/target-real/release/metavision-mcp /ws/metavision-mcp/metavision-mcp

FROM gradle:8.2-jdk17 AS build
WORKDIR /workspace
COPY build-headless.gradle settings.gradle build.gradle ./
RUN --mount=type=cache,target=/home/gradle/.gradle \
    gradle --no-daemon -b build-headless.gradle dependencies
COPY src ./src
COPY --from=rust /ws/metavision-parser/metavision-parser \
  /workspace/metavision-parser/target/release/metavision-parser
RUN --mount=type=cache,target=/home/gradle/.gradle \
    gradle --no-daemon -b build-headless.gradle jar -PskipRust

FROM eclipse-temurin:17-jre AS metavision
WORKDIR /app
ENV DEBIAN_FRONTEND=noninteractive
ENV DEBCONF_NONINTERACTIVE_SEEN=true
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
      libx11-6 \
      libxext6 \
      libxi6 \
      libxrender1 \
      libxtst6 \
      libgtk-3-0 \
      libgl1 \
      fonts-dejavu-core \
    || apt-get install -y --no-install-recommends libasound2t64 \
    && rm -rf /var/lib/apt/lists/* \
    && mkdir -p /config /out /app/native
COPY --from=build /workspace/build/libs/*.jar /app/metavision.jar
COPY --from=rust --chmod=755 /ws/metavision-parser/metavision-parser /app/native/metavision-parser
EXPOSE 8080
ENV JAVA_TOOL_OPTIONS="-Dprism.order=sw"
ENTRYPOINT ["java", "-cp", "/app/metavision.jar"]
CMD ["com.lycurg.metavisionfor1c.AnalysisWebServer", "--port", "8080"]

FROM debian:bookworm-slim AS metavision-mcp
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates libssl3 \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=rust-mcp --chmod=755 /ws/metavision-mcp/metavision-mcp /app/metavision-mcp
ENTRYPOINT ["/app/metavision-mcp"]
