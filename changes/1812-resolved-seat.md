### Changed (Leios votes, #1812)

- Under the Leios build, the record of a LeiosNotify peer's votes takes only a seat resolved in the committee forecast
  for the vote's own election slot, through types nothing else constructs, and loses a slot only by its two prunings, so
  it holds for each election at most the seats of its committee. The node accepts and refuses the same votes as before.
