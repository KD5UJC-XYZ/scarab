### Changed (Leios fetch, #1688)

- Under the Leios build the node sends a LeiosFetch request as soon as it has one, also while answers of that peer are
  outstanding, as rc-2026w51 does, and when it waits for work a stop ends the wait at once. Before, a request or a stop
  that came while an answer was outstanding waited for that answer. At the limit of 150 outstanding requests the next
  one waits for an answer, and is still sent before a stop that comes meanwhile.
- An endorser block that arrives once the client is stopping is dropped without being hashed.
