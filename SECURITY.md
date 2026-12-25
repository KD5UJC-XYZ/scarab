# Security policy

## Disclaimer

Scarab is **pre-release software**. It is not audited, not affiliated with or
endorsed by Input Output Global, Intersect, the Cardano Foundation or Emurgo, and it is **not for
mainnet funds or production stake pools**. It can forge blocks (`--forge`) and loads KES, VRF and
operational-certificate files; do not point it at keys that protect real value. It has not been
reviewed for side channels, denial of service or consensus safety against adversaries (see the
"not checked" list in [docs/compatibility.md](docs/compatibility.md)).

## Review planning

The [threat model](docs/security/threat-model.md) maps implemented boundaries and intended invariants
to source and regression controls. The [external review brief](docs/security/external-review.md)
proposes professional review priorities and deliverables, including the independent crypto review in
[#230](https://github.com/KD5UJC-XYZ/scarab/issues/230). These are review planning documents, not
completed independent assurance. The reviewer evidence bundle is deferred until an audit candidate
is selected. Reporting instructions below apply before, during and after any engagement.

## Supported versions

Only the `main` branch (and the latest tagged release) receives fixes.

## Scope

In scope, and welcome as reports:

- consensus or ledger divergence from the reference Haskell node (accepting what it rejects or the
  reverse), because it can split the node from the network: report with era, slot or block hash,
  transaction id if any, expected and actual result, and the source of truth;
- crashes, hangs or unbounded resource use triggered by network input, files or CBOR;
- mistakes in key handling (key material written, logged or exposed);
- vulnerabilities in the vendored or adapted cryptographic code (`crypto/`, `codec/`).

Out of scope: vulnerabilities in third-party dependencies that are already public (report them
upstream), and issues that require running the node as a mainnet block producer, which is
unsupported.

## Reporting

While Scarab is pre-release, two kinds of problem are reported privately:

- **A chain split.** Given the same blocks and the same rules, Scarab would judge a block differently
  from the reference (accept one it refuses, or refuse one it accepts), or select a different chain. A
  transaction's verdict counts when block validation depends on it, for example when Scarab would forge
  or accept a block holding a transaction the reference refuses; a difference in mempool admission alone
  does not.
- **A critical or high exploit against running nodes.** Something that can be used, remotely or locally,
  against nodes other people run, such as a remote crash, hang or memory exhaustion, or a way to obtain
  their key material. This is the problem's severity, judged by its impact, not the work priority of the
  issue that tracks it.

Report these through GitHub: on the repository, **Security -> Report a vulnerability** (a private
security advisory), and do not open a public issue for them.

A difference in verdict that only blocks or transactions of an era every public network has left can reach,
such as Byron, is not a chain split in this sense, since it can split no public network: it is reported and
fixed in public. Scarab is made robust against such a defect where it can be, and where that makes Scarab
differ from the reference, the difference is recorded as a Deviation ([REF-4](docs/design-rules.md#ref-4)) in
the [decisions register](docs/decisions.md). This concerns the first kind only: an exploit of the second kind
is judged as above, whatever the era of the block or transaction that carries it.

Every other problem, when neither condition above applies, is reported publicly with the issue templates
("bug", or the audit form for a review finding) and fixed in public: lower-severity problems, and
usually configuration, local files, node-to-client answers and differences from the reference that cannot
split the chain. Describe the problem and the reference's behaviour.

You will get an acknowledgement as soon as a maintainer reads a report; this project is run by
a small team, so there is no response-time guarantee.

## Keys and secrets

- Never commit signing keys (`*.skey`, `*.key`, KES, VRF, cold or payment keys) or node sockets;
  `.gitignore` covers common patterns but is not a safeguard.
- The devnet generates throwaway keys inside its run directory (`${SCARAB_DATA_DIR:-/tmp/scarab}`);
  the scenarios mount key files read-only with mode 0400. Fixtures contain public chain data or
  throwaway sandbox keys only.
- If you committed a secret by mistake, treat it as compromised, tell a maintainer privately and
  rotate it before anything else.
