### Fixed (node, #1555)

- A topology's SRV relay, a local, public or bootstrap root, is queried by its name as written, a
  `.` appended, with no `_cardano._tcp.` put in front, as the reference asks for
  `RelayAccessSRVDomain d` (`dispatchLookupWithTTL`) under every build; a name without the prefix
  was queried as `_cardano._tcp.<name>`, so a topology could find peers under Scarab that it finds
  none for under the reference, or the reverse. A ledger or peer-snapshot SRV relay still gets the
  prefix (`prefixLedgerRelayAccessPoint`). No devnet scenario or bundled topology names an SRV root.
