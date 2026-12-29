# SPDX-License-Identifier: Apache-2.0
# Uses the released Plutus packages of the context oracle's image; its recipe is ../context/README.md.
FROM scarab-plutus176-context-reference:local
COPY scripts/oracle/plutus/timing/Main.hs /oracle/timing/Main.hs
RUN ghc -O1 -threaded -rtsopts "-with-rtsopts=-T -A16m" -Wall -Werror \
      -package-db "$(ls -d /root/.local/state/cabal/store/ghc-9.10.3-*/package.db)" \
      -package plutus-ledger-api -package aeson -package base16-bytestring -package mtl -package bytestring \
      -outputdir /tmp/timing -o /usr/local/bin/scarab-plutus-timing /oracle/timing/Main.hs
ENTRYPOINT ["/usr/local/bin/scarab-plutus-timing"]
