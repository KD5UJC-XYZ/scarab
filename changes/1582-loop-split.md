### Changed (plutus evaluator speed, #1582)

- The own UPLC evaluator's machine loop is small enough for the JIT to compile with its common transitions inlined:
  each term is matched once, a step is counted by the transition that acts on it and the counted steps are spent
  when the loop next turns, before anything else is done, and the rare transitions (`constr`, `case`, failures) are
  methods of their own. Every result, budget, log and failure is the same as before. On a development machine the
  `uplc-turbo` corpus evaluates in about 0.53 of the time it took with the builtins' success-only forms alone.
- `CekLoopSuite` checks the machine against the machine before the change on generated terms and loops past the
  slippage, at every CPU or memory limit up to what each spends, and on terms as deep as a script may make them, on
  a small stack.
