# SPDX-License-Identifier: Apache-2.0
# docker build -f gnark/Dockerfile --output out/gnark .   (context: scripts/bench/bls)
FROM golang:1.27.5-bookworm AS build
WORKDIR /w
COPY gnark/go.mod gnark/go.sum ./
RUN go mod download && go mod verify
COPY scarab_bls.h gnark/shim.go ./
RUN CGO_ENABLED=1 GOAMD64=v1 \
      go build -p 4 -trimpath -buildvcs=false -buildmode=c-shared -ldflags "-s -w" -o libsb_gnark.so .
FROM scratch
COPY --from=build /w/libsb_gnark.so /
