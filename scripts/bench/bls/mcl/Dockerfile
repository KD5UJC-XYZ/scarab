# SPDX-License-Identifier: Apache-2.0
# docker build -f mcl/Dockerfile --output out/mcl .   (context: scripts/bench/bls)
# libsb_mcl.so: mcl as it is built by default, which writes its field code into executable memory at run time.
# libsb_mcl_static.so: the same code assembled at build time (MCL_STATIC_CODE=1). Both choose by CPU at run time.
FROM gcc:14.2.0 AS build
RUN apt-get update -q && apt-get install -qy --no-install-recommends nasm
# v4.51
RUN git clone -q https://github.com/herumi/mcl /mcl \
 && git -C /mcl checkout -q ef3dcdab3fc870a733132796152f31e8d4ec9307 \
 && cp -r /mcl /mcl-static
# GMP is for mcl's tests alone. The dependency of obj/static_code.o is built first: its rule is not parallel-safe.
RUN make -C /mcl -j4 lib/libmcl.a MCL_USE_GMP_LIB=0
RUN make -C /mcl-static src/static_code.asm \
 && make -C /mcl-static -j4 lib/libmcl.a MCL_STATIC_CODE=1 MCL_USE_GMP_LIB=0
WORKDIR /w
COPY scarab_bls.h mcl/shim.cpp ./
RUN set -e; for v in "mcl /mcl" "mcl_static /mcl-static -DMCL_STATIC_CODE"; do set -- $v; n=$1; d=$2; shift 2; \
      g++ -O2 -fPIC -shared -Wall -Wextra -Werror -fvisibility=hidden -DNDEBUG -DMCL_FP_BIT=384 -DMCL_FR_BIT=256 "$@" \
        -I$d/include -I. shim.cpp $d/lib/libmcl.a -static-libstdc++ -static-libgcc -s \
        -Wl,--exclude-libs,ALL -Wl,-z,noexecstack -Wl,-z,defs -o libsb_$n.so; \
    done
FROM scratch
COPY --from=build /w/libsb_mcl.so /w/libsb_mcl_static.so /
