### Changed (Leios fetch, #1688)

- A peer session started without the node's shared block pool, as the capture tool starts one, takes its fetch
  decisions under the peer's reference build. Under the Leios build it matched every block it fetched as claiming no
  certificate.
