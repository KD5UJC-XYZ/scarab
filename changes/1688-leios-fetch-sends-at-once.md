### Changed (Leios fetch, #1688)

- Under the Leios build the node sends a LeiosFetch request as soon as it has one, also while answers of that peer are
  outstanding, as rc-2026w51 does, and takes a stop as soon as it is given. Before, a request or a stop that came while
  an answer was outstanding waited for that answer.
