### Changed (Leios fetch client, #1809)

- The pipelined LeiosFetch client awaits a reply from before it sends the request, as rc-2026w51 does: a reply that
  comes while the send has yet to return is handled at once, and the 60-second limit of a reply no longer waits for
  the send of its request to return.

### Added (Leios fetch kernel and client, #1809)

- The rest of rc-2026w51's fetch client beside the one the node runs: one state for the upstream peers, their offers
  and requests, the announcements and forged endorser blocks still to be taken in, and the coordinator that decides
  what is asked of which peer as soon as an offer, a reply or a request's deadline calls for it, with no 20 milliseconds
  between two decisions. The node does not use it yet.
