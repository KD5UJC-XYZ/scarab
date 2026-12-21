### Changed (Leios fetch, #1688)

- A peer session started without the node's shared block pool, as the capture tool starts one, takes its fetch
  decisions under the build it reads Dijkstra headers under: the one it names, or the Leios build where it names
  none, as its header and block decoding already did. It matched every certifying block it fetched as claiming no
  certificate, under the Leios build and with no build named.
- A block whose header a session read as the Leios build's, fetched for decisions that hold no certificate values,
  is matched as unrevealed rather than as claiming none, so its claim is never refused for that.
- Under 11.1 and 11.2 a peer's candidate neither looks up nor keeps a certificate value for each header it rolls
  forward: those releases' candidate headers hold none, and their fetch never read it.
- Under the Leios build a header is no longer decoded and hashed a second time after its validation to read whether
  its block claims a certificate: validation keeps what it read.
