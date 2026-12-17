### Changed (the Leios vote round of rc-2026w50, #1812)

- The voter casts its votes as rc-2026w50 does. Once the window opens and no equivocation is seen, the votes of
  every seat are decided on while the round is still current, and that concludes the round: the node votes in no
  other election of that slot, whatever its vote state answers. Before, a round whose votes were all refused by
  the vote state left the next election of the slot open. The tip is no longer looked at when the votes are cast;
  a round no longer current is ended silently, and its window's end says why.
- `leiosVoted` is traced for each vote decided on, before the vote state is asked, and carries `ebHash` and
  `ebSlot`; a vote the vote state does not add is then also `leiosNotVoted` with `VoteNotAdded`, one per vote.
  The seat's weight is no longer on `leiosVoted`; `leiosVoteAcquired` has it.
