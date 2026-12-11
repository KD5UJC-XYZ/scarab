### Changed (Leios voting, #1573)

- Under the Leios build, the node keeps the last two Leios committees it seated, so around an epoch boundary, where
  the block rules read the new epoch's committee while the vote elections still read the old one, each is seated once
  rather than again at every read. Nothing a peer, client or operator sees changes.
