### Changed (Leios fetch, #1688)

- A peer session started without the node's shared block pool, as the capture tool starts one, takes its fetch
  decisions under the peer's reference build. Under the Leios build it matched every block it fetched as claiming no
  certificate.
- Under 11.1 and 11.2 a peer's candidate neither looks up nor keeps a certificate value for each header it rolls
  forward: those releases' candidate headers hold none, and their fetch never read it.
- Under the Leios build a header is no longer decoded and hashed a second time after its validation to read whether
  its block claims a certificate: validation keeps what it read.
