# SPDX-License-Identifier: Apache-2.0
# docker build -f arkworks/Dockerfile --output out/arkworks .   (context: scripts/bench/bls)
# rustc 1.100.1. The crates are pinned by Cargo.lock with their checksums; those of arkworks are algebra v0.6.0,
# commit a5460be2d98e709133f3947eae535d3d67ca3355. The choice of assembly is made at compile time, hence two files.
FROM rust:bookworm@sha256:e8e9a26557403bec5a37ba8b0c3f57ec0992f984ade7dee820071ab418a86b85 AS build
WORKDIR /w
COPY arkworks/Cargo.toml arkworks/Cargo.lock ./
COPY arkworks/src src
RUN cargo fetch --locked
RUN cargo build --release --locked --offline -j4 --target-dir portable \
 && RUSTFLAGS="-C target-feature=+adx,+bmi2" \
      cargo build --release --locked --offline -j4 --features asm --target-dir native \
 && mkdir /so \
 && cp portable/release/libsb_arkworks.so /so/libsb_arkworks.so \
 && cp native/release/libsb_arkworks.so /so/libsb_arkworks_native.so \
 && strip --strip-unneeded /so/*.so
FROM scratch
COPY --from=build /so/ /
