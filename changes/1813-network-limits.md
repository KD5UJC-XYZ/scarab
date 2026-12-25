### Fixed (three limits and refusals of the reference's network, #1813)

- `--chain-sync-high` above 7,214 is refused under the `11.2` and Leios builds: a peer of those builds holds at most
  7,214 unread ChainSync requests and closes a connection that exceeds that. The default is 300.
- Under the Leios build a PeerSharing message is at most 5,752 bytes, as in rc-2026w51 and already under `11.2`; it
  was 5,760.
- A peer's data for a mini-protocol the connection did not agree ends it as an unknown mini-protocol whichever side sent
  it. On an initiator-only connection it could be reported as sent in the wrong direction. The connection ended
  before too.
