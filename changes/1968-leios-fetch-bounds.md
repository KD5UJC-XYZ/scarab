### Changed (the Leios fetch's standing of a peer for bodies and its bound on transaction requests, #1968)

- On the Leios build, a peer that lets the deadline of a request for an endorser block's body pass, while the body is
  still needed, is charged a body score, kept as the closure score is (it fades with a half-life of ten minutes).
  Bodies are asked of the peers without one first, and a peer without one may be asked for a body that only peers
  with one, or blocked ones, are asked for. Peers that answer in time are asked as before. The charge is logged as
  `PenaltyCharged` with `job` null, and such a copy as `HedgeOpened` with the cause `ChargedBodySource`.
- On the Leios build, the LeiosFetch server reads the transactions a request names a window at a time, and ends the
  connection once they pass 500,000 bytes, the most the reference's client asks for in one request. A request
  within that bound is answered as before.
