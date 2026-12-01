### Changed (Plutus evaluation, #1475)

- The own UPLC evaluator's `multiplyInteger` multiplies large integers in less time and with far less allocation.
  A product whose operands are of very unequal sizes is computed as balanced products of pieces of the larger
  operand, and a large product by a number-theoretic transform over one prime, exact for every product it is given
  and given only those its proof covers (transforms of at most 2^22 16-bit coefficients, which holds every product a
  script can make under today's costs and budgets; a larger one is still `BigInteger.multiply`'s). Every product whose smaller operand is below 40 64-bit words, and every other the
  thresholds leave out, is still `BigInteger.multiply`'s. Every result, budget, log and failure is the same as
  before: the cost is still charged from the operands' sizes before the product is computed. `MultiplicationSuite`
  and the fuzz target `integer-multiplication` compare every method with `BigInteger.multiply`.
