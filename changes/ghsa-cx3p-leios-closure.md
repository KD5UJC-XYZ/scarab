### Fixed (Leios endorser-block store)

- Under the Leios build, the endorser-block store reads an endorser block's closure from its immutable
  partition, where the closure is held whole, while its volatile partition holds the block's body without
  every transaction. An endorser block that was copied to the immutable partition, evicted from the
  volatile one and announced again, its body fetched again before its transactions, no longer reads as
  having no closure, so a start that replays a ranking block certifying it from the immutable chain
  applies its closure and goes on, where it stopped at that block on every start. The forger still
  does not certify such an endorser block while its volatile partition holds the body without every
  transaction, as the reference's forge does not. Nothing the store writes changes.
