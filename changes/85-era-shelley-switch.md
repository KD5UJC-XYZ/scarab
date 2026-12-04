### Changed (era types, #85)

- The node applies Shelley, Allegra and Mary blocks with their era rules (Shelley's BBODY, which Allegra's and
  Mary's are, on the era types) in place of the flat rules, as it applies the blocks of every later era. The block
  is read once, by its era's reader from its segments in the reference's order, by the verification cache ahead of
  the rules or by the rules, and the cache checks the witnesses the era's UTXOW asks for. The state is as before.
  These eras' blocks run no script, so the script speculation no longer looks at them.
- A refused Shelley, Allegra or Mary block names every failure its rules record, in the reference's order, where it
  named the first; a block refused on failures recorded before a defect of this node is refused as the reference
  refuses it, the defect named in the refusal's reason. A block whose bytes its era's reader refuses is refused for
  the reader's cause, before the checks of its header.
- A Shelley, Allegra or Mary block whose rules meet a state or a store of this node's own is withheld
  (`blockNoVerdict`, kind `defect`); nobody is blamed and the node goes on.
- The mempool, local submission and the tick and epoch rules of these eras stay on the flat rules.
