### Changed (Leios notify, #1678)

- Under the Leios build the node relays announcements, offers and votes to its LeiosNotify peers from one log, as
  rc-2026w51 does. A peer that connects late, reconnects or falls behind is served everything still worth relaying,
  in order. Before, each was dropped for a peer with no request open at that moment, and a peer that connected later
  started with nothing, so it could miss the node's own endorser block or votes.
- Votes that follow one another are sent in one message, at most sixteen.
- What was not sent by its deadline is dropped from the log once a second, so a slow peer is no longer sent a vote it
  would disconnect the node for.
- A vote is counted and queued for relaying as one step, and an announcement whose election was pruned while it was
  validated is not relayed.
