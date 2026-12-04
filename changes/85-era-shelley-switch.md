### Changed (era types, #85)

- The node applies Shelley, Allegra and Mary blocks with their era rules (Shelley's BBODY, which Allegra's and
  Mary's are, on the era types) in place of the flat rules, as it applies the blocks of every later era. The block
  is read once, by its era's reader from its segments in the reference's order, by the verification cache ahead of
  the rules or by the rules, and the cache checks the witnesses the era's UTXOW asks for. The state is as before.
  These eras' blocks run no Plutus script, so the script speculation no longer reads them.
- A Shelley, Allegra or Mary block refused by BBODY names every failure its rules record, in the reference's order,
  where it named the first; a block refused on failures recorded before a defect of this node is refused as the
  reference refuses it, the defect named in the refusal's reason. Some refusals of these eras' blocks still come
  before BBODY and name one cause (the first two as for Alonzo, Babbage and Conway; a configured header checkpoint can
  refuse a block before any of them): a declared body size or hash that differs from the body's is refused on its own,
  not with LEDGERS's failures; with header-first validation off, a header's TPraos failure is reported before the
  ledger's; and a block that reaches the rules with bytes its era's reader refuses is refused for the reader's cause,
  before the checks of its header. A block delivered by BlockFetch, or read back from the received log, is still
  decoded by the flat block decoder first, so a block with two faults can be refused for the cause that decoder
  meets first.
- A Shelley, Allegra or Mary block whose rules meet a state or a store of this node's own is withheld while the node
  follows its peers (`blockNoVerdict`, kind `defect`); nobody is blamed and the node goes on. On a restart's replay
  of the stored tail the same error stops the start before the tail is adopted. That includes a layout the node's
  build does not implement and a pool's parameters in another layout than the node's own state of the pool.
- The mempool, local submission and the tick and epoch rules of these eras stay on the flat rules.
