# SPDX-License-Identifier: Apache-2.0
# Reuses the complete crypto build of the parent oracle; only the harness changes.
FROM scarab-plutus175-oracle:local
LABEL xyz.kd5ujc.scarab.kind=oracle
COPY scripts/oracle/plutus/bls/Main.hs /source/scarab-oracle/Main.hs
RUN sed -i "s/base, aeson/base, cardano-crypto-class, aeson/" /source/scarab-oracle/scarab-plutus-oracle.cabal
RUN test "$(git rev-parse HEAD)" = "507cab8cf6192e5143f12be5b2d3005a2928dc6d" \
 && test "$(git -C /tmp/blst rev-parse HEAD)" = "6d960cd05d6fe2b5bc9ba161edf0c1a131b87c4c" \
 && git -C /tmp/blst diff --exit-code \
 && git diff --exit-code -- plutus-core plutus-ledger-api plutus-tx \
 && cabal build scarab-plutus-oracle --offline --jobs=2 \
 && cp "$(cabal list-bin scarab-plutus-oracle)" /usr/local/bin/scarab-plutus-oracle
