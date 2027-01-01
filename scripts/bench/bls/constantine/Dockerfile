# SPDX-License-Identifier: Apache-2.0
# docker build -f constantine/Dockerfile --output out/constantine .   (context: scripts/bench/bls)
FROM gcc:14.2.0 AS build
RUN apt-get update -qq && apt-get install -qq -y --no-install-recommends \
      clang-19=1:19.1.7-3~deb12u1 lld-19=1:19.1.7-3~deb12u1 \
 && ln -s /usr/bin/clang-19 /usr/local/bin/clang && ln -s /usr/bin/ld.lld-19 /usr/local/bin/ld.lld
RUN curl -fsSL -o /nim.tar.xz https://nim-lang.org/download/nim-2.2.8-linux_x64.tar.xz \
 && echo "eed763d0f8ed849781198fe18730638eb520e5ada81d8bc916f8d3c1b256dd6e  /nim.tar.xz" | sha256sum -c \
 && mkdir /nim && tar xf /nim.tar.xz -C /nim --strip-components=1
# The tag v0.2.0.
RUN git clone -q https://github.com/mratsim/constantine /constantine \
 && git -C /constantine checkout -q 8d6a6a38b90fb8ee3ec2230839773e69aab36d80
WORKDIR /w
COPY constantine/shim.nim ./
RUN echo '{ global: sb_*; local: *; };' > exports
# The flags of the library's own task make_lib (constantine.nimble), with CC=clang as its README advises.
ARG LTO="-d:lto"
RUN /nim/bin/nim c --cc:clang $LTO --parallelBuild:4 --tlsEmulation=off -d:danger --panics:on -d:noSignalHandler \
      --mm:arc -d:useMalloc --hints:off --warnings:off --passC:-fno-semantic-interposition \
      --passC:-falign-functions=64 --passC:-fmerge-all-constants --threads:on --noMain --app:lib \
      --nimMainPrefix:ctt_init_ --path:/constantine --passL:-Wl,--version-script=/w/exports --passL:-s \
      --nimcache:/w/c --out:/w/libsb_constantine.so shim.nim \
 && nm -D --defined-only libsb_constantine.so && ldd libsb_constantine.so
FROM scratch
COPY --from=build /w/libsb_constantine.so /
