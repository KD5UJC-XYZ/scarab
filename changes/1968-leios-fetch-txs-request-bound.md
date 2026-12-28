### Changed (the Leios fetch server's bound on transaction requests, #1968)

- On the Leios build, the LeiosFetch server reads the transactions a request names a window at a time, and ends the
  connection once they pass 500,000 bytes, the most the reference's client asks for in one request. A request
  within that bound is answered as before.
