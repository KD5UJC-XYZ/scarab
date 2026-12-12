### Changed (storage, #85)

- Conway's governance state holds its proposals in the era's typed form, as the reference's and
  Dijkstra's state do. The bytes written are unchanged: no format version bump, no migration, and no
  schema fingerprint or snapshot fixture change.
- A native ledger snapshot whose Conway proposals `mkProposals` refuses (an action that attaches to no
  tree, or one action id recorded twice) is now refused at restore and deleted, as a snapshot that does
  not decode is: the restore takes an older snapshot, or none.
