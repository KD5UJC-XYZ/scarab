# syntax=docker/dockerfile:1
FROM scarab-plutus176-context-reference:local
ARG BUILD
WORKDIR /oracle/dijkstra-mempool
COPY fetch.sh ${BUILD}/sources.txt ./
RUN mkdir sources && while read -r repository commit; do sh fetch.sh "$repository" "$commit" "sources/$repository"; done < sources.txt
COPY ${BUILD}/cabal.project ./cabal.project
COPY harness.cabal harness/scarab-dijkstra-mempool-oracle.cabal
RUN cabal update && cabal build scarab-dijkstra-mempool-oracle --only-dependencies --jobs=6 --extra-lib-dirs=/usr/local/lib && cabal freeze
