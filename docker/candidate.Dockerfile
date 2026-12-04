# SPDX-License-Identifier: Apache-2.0
# Linux/amd64 Temurin 25.0.4.1+1 JRE on Ubuntu 24.04 LTS (noble): tag eclipse-temurin:25.0.4.1_1-jre-noble, index
# digest checked on 2026-12-03 (the same Java release as the verified builder). Not the Ubuntu 26.04 (resolute) variant,
# whose base carries Canonical's Pebble service manager, a GPL-3.0 binary the node does not use.
FROM eclipse-temurin@sha256:ce8543ddd3070ccbeaac2106a74c9387ddeb8d47a1c43348345715c1ef245c7f
ARG SCARAB_VERSION
ARG SCARAB_COMMIT
LABEL org.opencontainers.image.title="Scarab" \
      org.opencontainers.image.source="https://github.com/KD5UJC-XYZ/scarab" \
      org.opencontainers.image.version=$SCARAB_VERSION \
      org.opencontainers.image.revision=$SCARAB_COMMIT \
      org.opencontainers.image.licenses="Apache-2.0"
ENV MALLOC_ARENA_MAX=2
WORKDIR /opt/scarab
COPY --chmod=0444 app.jar /opt/scarab/scarab.jar
COPY --chmod=0555 scarab-jvm /opt/scarab/scarab-jvm
USER 10001:10001
# scripts/scarab-jvm starts the JVM so that a forging node's keys stay off disk (docs/running/forging.md, "Keys in
# memory"), then execs the base image's java, named by its path, with these arguments; the container's arguments
# follow the JAR, so they reach the node, not the JVM. Scala 3's lazy vals (scala.runtime.LazyVals, still in 3.9) use
# sun.misc.Unsafe, on which Java 25 warns once per process (JEP 498); the flag allows it without the warning.
ENTRYPOINT ["/opt/scarab/scarab-jvm", "/opt/java/openjdk/bin/java", "--sun-misc-unsafe-memory-access=allow", "-jar", "/opt/scarab/scarab.jar"]
