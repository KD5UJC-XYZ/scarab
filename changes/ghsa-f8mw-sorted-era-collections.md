### Fixed (ledger decoding)

- The era types hold these maps and sets they read from a block or a transaction at sorted types, in the order of their keys, as the reference's `Map` and `Set` are ordered:
  - Dijkstra's withdrawals, required guards, direct deposits and account balance intervals;
  - a proposal's treasury withdrawals and committee members in Conway and Dijkstra;
  - the instantaneous rewards and parameter update proposals of the eras before Conway;
  - the inputs a block reads from the UTxO set, Dijkstra's and an endorser block's closure included.

  Keys that share a hash code no longer make one costlier to build.
- Before decoder version 9, a fetched block's auxiliary data indices are kept in a sorted map until they are checked.
- A fetched Byron body's check reads its update proposal's installer metadata without building a map.
