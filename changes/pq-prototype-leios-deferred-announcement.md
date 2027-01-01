### Fixed (Leios notify client, pq-prototype branch)

- An announcement whose header reuses an operational certificate after a block this node does not hold (the other side
  of a slot battle) is still put off, but it is now counted as its peer's, as the reference counts every announcement it
  does not refuse. The peer's offers of that endorser block and its votes for the announcing block are taken; before,
  the first such offer ended the connection (`BlockOfferWithoutAnnouncement`), to every peer that relayed the
  announcement. Up to 16 announcements of one peer are kept and judged again before that peer's later replies, and a
  repeat of one on the same connection is refused as any repeat is. New Debug log line `leiosNotifyDeferred`.
