### Changed (ledger, #85)

- The node applies Alonzo and Babbage blocks with their era rules (Alonzo's BBODY, which Babbage's is, on the
  era types), serially or through `--plutus-workers`, in place of the flat rules, as it applies Conway blocks;
  blocks of Shelley, Allegra and Mary are unchanged. The block is read once into the era's types, by the
  verification cache ahead of the rules or by the rules, and the cache and the script speculation ask what the
  era rules ask. The state, the phase-2 counters and `--plutus-cases` are as before, but for the text of an
  uncollected Alonzo or Babbage transaction's case, which names the era's collection failures.
- A refused Alonzo or Babbage block names every failure its rules record, in the reference's order, where it
  named the first. A block refused on failures recorded before a defect of this node is refused as the
  reference refuses it, the defect named in the refusal's reason.
- An Alonzo or Babbage block whose rules meet a state, a store or a limit of this node's own is withheld
  (`blockNoVerdict`, kind `evaluation` or `defect`); nobody is blamed and the node goes on.
- The governance record's stored proposals are read through the era's glue as the flat rule applies them: a
  field an earlier build kept unread, or stored in a form the era's decoder refuses, no longer makes the record
  unreadable. Nothing stored changes.
