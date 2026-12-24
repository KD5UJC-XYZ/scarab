### Changed (Leios fetch client, #1809)

- The pipelined LeiosFetch client awaits a reply from before it sends the request, as rc-2026w51 does: a reply that
  comes while the send has yet to return is handled at once, and the 60-second limit of a reply no longer waits for
  the send of its request to return.

- The node fetches endorser blocks by rc-2026w51's policy. What is asked of which peer is decided as soon as an offer, a
  reply or a request's deadline calls for it, with no 20 milliseconds between two decisions. A closure is asked for in
  requests of about 20,000 bytes rather than of up to 500,000, at most 262,144 bytes and four bodies at a peer at once
  rather than five million bytes; a request that takes longer than the connection's round trip and a rate of 300,000
  bits a second allow is asked of another peer as well, and a peer that lets requests stall comes later for new
  transactions.
- A connection's ChainSync, LeiosNotify and LeiosFetch clients end together with the first of them, and the connection is
  reported lost for what ended that one.
- The announcement in a header that a peer's ChainSync brings is accepted before the endorser block the header
  certifies is recorded as offered, as rc-2026w51 does it, so it is kept also when that certification costs the peer
  its connection.
