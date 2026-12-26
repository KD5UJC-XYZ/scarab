### Changed (Leios votes, #1812)

- Under the Leios build the node forgets the votes a LeiosNotify peer sent for a slot a minute after they stop counting, as
  rc-2026w51 does. Before, it kept them until its immutable tip passed the slot. Once they are forgotten, another vote for
  the slot is refused as too late, whatever the clock then reads.
- What the node remembers of a peer that sends nothing more is pruned too, where it waited for the peer's next message.
- A vote of a seat its committee does not have ends the peer's connection as the vote arrives, also for an announcement
  the node did not accept.
