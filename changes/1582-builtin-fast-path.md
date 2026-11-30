### Changed (Plutus evaluation, #1582)

- The own UPLC evaluator takes the plain success case of the 25 builtins scripts apply most (among them `headList`,
  `ifThenElse`, `tailList`, `unConstrData`, `sndPair`, `chooseList`, `fstPair` and `equalsInteger`) by one function
  per builtin of the arguments as the machine holds them, instead of the generic unlifting, reading and outcome of
  every builtin. Every result, budget, log and failure is the same as before: the function spends the cost the
  costing gives before it computes the result, and leaves anything else to the path every builtin takes, a failure,
  a log line, an exhausted budget and an argument outside a variant's bound among them (`trace` has no such
  function). `FastApplicationSuite` compares it with that path in every semantics variant, under the default cost
  models and cost models of every shape.
