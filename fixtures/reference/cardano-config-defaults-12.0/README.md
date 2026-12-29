<!-- SPDX-License-Identifier: Apache-2.0 -->
# cardano-config 5.0.0.0's role defaults

`config.blockproducer.json` and `config.relay.json` are cardano-config's `defaults/` files at
`a0a47d43040c79d587846e0ff6a17d529e1245c8` (5.0.0.0, the version cardano-node 12.0.0 links), byte for byte. They are
what [cardano-config-defaults](../cardano-config-defaults/README.md) is for cardano-node 11.2.4: `RoleDefaults` holds
the same objects in code, and `Resolve12Suite` (node) checks they are these. cardano-config is under the Apache
License 2.0 ([its licence](../../licenses/cardano-config-LICENSE)).

| file | sha256 |
|---|---|
| `config.blockproducer.json` | `2a1fda784cb8a1c9bdd3f6d576cfd3e1d37aa3a33cde7794af33be8a1be8f240` |
| `config.relay.json` | `c7e5bd97f90e58b6869db8f2e92189a0302fba1336d70e1142ff977d6f036b72` |
