# SPDX-License-Identifier: Apache-2.0
# docker build -f blst/Dockerfile --output out/blst .   (context: scripts/bench/bls)
FROM gcc:14.2.0 AS build
RUN git clone -q https://github.com/supranational/blst /blst \
 && git -C /blst checkout -q 54e6e55674722fc2797ebb4bbb71b26d881eb4b8
WORKDIR /w
RUN cd /blst && ./build.sh -D__BLST_PORTABLE__ -fPIC
COPY scarab_bls.h blst/shim.c ./
RUN gcc -O2 -fPIC -shared -Wall -Wextra -Werror -I/blst/bindings -I. shim.c /blst/libblst.a \
      -Wl,--exclude-libs,ALL -o libsb_blst.so
FROM scratch
COPY --from=build /w/libsb_blst.so /
