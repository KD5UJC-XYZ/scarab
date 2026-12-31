# SPDX-License-Identifier: Apache-2.0
# Reuses the complete crypto build of the parent oracle; only the harness changes. The parent is named by its digest,
# which has no default, so the record of the image it was built from cannot differ from the one used.
ARG BASE_DIGEST
FROM scarab-plutus175-oracle@${BASE_DIGEST}
ARG BASE_DIGEST
LABEL xyz.kd5ujc.scarab.kind=oracle
COPY scripts/oracle/plutus/bls/Main.hs /source/scarab-oracle/Main.hs
COPY scripts/oracle/plutus/bls/record.pl /source/scarab-oracle/record.pl
RUN sed -i "s/base, aeson/base, cardano-crypto-class, aeson/" /source/scarab-oracle/scarab-plutus-oracle.cabal
COPY scripts/oracle/plutus/bls/Dockerfile /source/scarab-oracle/Dockerfile
# Against the commit, so that a staged change counts too; an untracked file under the packages is refused as well.
RUN git -C /tmp/blst diff HEAD --exit-code \
 && changed="$(git status --porcelain -- plutus-core plutus-ledger-api plutus-tx)" && test -z "$changed" \
 && cabal build scarab-plutus-oracle --offline --jobs=2 \
 && cp "$(cabal list-bin scarab-plutus-oracle)" /usr/local/bin/scarab-plutus-oracle \
 && scarab-plutus-oracle --self-test \
 && perl scarab-oracle/record.pl "${BASE_DIGEST}" > /usr/local/share/scarab-oracle.json
