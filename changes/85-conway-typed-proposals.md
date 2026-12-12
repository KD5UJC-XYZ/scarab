### Changed (storage, #85)

- Conway's governance state holds its proposals in the era's typed form, as the reference's and
  Dijkstra's state do. The bytes written are unchanged: no format version bump, no migration, and no
  schema fingerprint or snapshot fixture change.
- A native ledger snapshot whose Conway proposals `mkProposals` refuses (an action that attaches to no
  tree, or one action id recorded twice) is now refused at restore and deleted, as a snapshot that does
  not decode is: the restore takes an older snapshot, or none.
- A Haskell ledger state imported in the Reference layout, or an SCLS overlay, whose Conway proposals
  the reference's decoder refuses is now refused when it loads, as the reference refuses it; before,
  it loaded and Conway's rules failed at their first read of the proposals.
