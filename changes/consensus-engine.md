### Added (consensus engine)

- The module `consensus-engine` answers two questions for programs that run no node: whether a header from Shelley to
  Conway is valid next on a chain, given the ledger it is forecast from, and which of two chains the reference prefers. A
  `Selection` is a chain with an immutable tip and a rollback limit, and a `Candidate` a fork of it that can go on, roll
  back and be adopted. What this build could not decide is a `NoVerdict`, never a refusal. It adds no rule and changes no
  behaviour of the node (`docs/design/consensus-engine.md`).
