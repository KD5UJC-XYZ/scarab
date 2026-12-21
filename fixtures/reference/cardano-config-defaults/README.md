<!-- SPDX-License-Identifier: Apache-2.0 -->
# cardano-config's role defaults

`config.blockproducer.json` and `config.relay.json` are cardano-config's `defaults/` files at
`6ab54503e3ca6912cddb746185053b530b491a11` (2.2.3.0, the version cardano-node 11.2.4 links), byte for byte. The
reference compiles them into its binary; resolution merges the user's configuration over the `Configuration` object
of the one for the node's role. `RoleDefaults` holds the same objects in code, and `ResolveSuite` (node) checks they
are these. cardano-config is under the Apache License 2.0 ([its licence](../../licenses/cardano-config-LICENSE)).

| file | sha256 |
|---|---|
| `config.blockproducer.json` | `3988f3fe8980e06d5ccbd508dededa368b5c2bb69de88e57a875ad86d10f778d` |
| `config.relay.json` | `aa2b54d5345779fabaed5fb1e8039c9d6e7f7c2db67bdcc5b38ce42f6fce306e` |
