### Fixed (Leios mini-protocols, #1573)

- Under the Leios build, LeiosNotify and LeiosFetch read a message as rc-2026w49's `decodeRecordSum` does (a definite
  or indefinite list, its length or break checked after the fields); MsgLeiosVotes holds 1 to 16 votes; a LeiosNotify
  reply in Busy takes at most 1,536 bytes; and the ingress queues are rc-2026w49's: 1,000 LeiosNotify replies of 1,536
  bytes, and for LeiosFetch the bytes of five endorser-block closures of 12 MB, each fetched in replies of at most
  600,010 bytes in Block and 550,000 in BlockTxs. Before, a peer's outstanding LeiosNotify replies past 1 MiB, which the
  reference accepts, ended the connection.
- Node-to-node handshake version data is refused in the reference's order and words, its term shown as cborg shows it.
- A stored certifying block whose body does not decode is `Undecodable` on the local ChainSync, as the reference sends
  it, rather than passed on as stored.
