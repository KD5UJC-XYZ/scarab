### Changed (plutus, #1403)

- `divideInteger`, `modInteger`, `quotientInteger` and `remainderInteger` divide long integers in less time: a long
  quotient by a divisor of 33 bits to 128 64-bit words is computed by schoolbook division on 64-bit limbs, and every
  other division is `BigInteger`'s, as before. The slowest transaction of divisions measured went from 418 to 235 ms. A
  quotient of mostly zeros, of ones or of 32-bit digits can take longer than before, and a short divisor allocates more
  (section 79 of the performance log). The results, the costs and the failures are the same. `DivisionSuite` and the fuzz
  target `integer-division` compare them with `BigInteger`.
