### Changed (plutus, #1403)

- `divideInteger`, `modInteger`, `quotientInteger` and `remainderInteger` divide long integers in less time: a long
  quotient by a divisor of at most 128 64-bit words is computed by schoolbook division on 64-bit limbs, and every other
  division is `BigInteger`'s, as before. The results, the costs and the failures are the same. `DivisionSuite` and
  the fuzz target `integer-division` compare them with `BigInteger`.
