### Fixed (peer selection, #1002)

- The peers learnt from peer-share answers are taken as the reference's governor takes them: the objective is
  filled from the answers' peers in salted-hash order before duplicates are dropped, so a peer two answers name
  counts twice, and the second phase asks for the objective less the peers taken.
