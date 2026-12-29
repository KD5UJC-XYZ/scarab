### Changed (plutus, #1403)

- `divideInteger`, `modInteger`, `quotientInteger` and `remainderInteger` divide long integers in less time: a long
  quotient by a divisor of 33 bits to 128 64-bit words, once the power of two that both operands have in common is
  taken out, is computed by schoolbook division on 64-bit limbs, and every other division, one of a dividend longer
  than 2^30 bits among them, is `BigInteger`'s, as before.
  The slowest transaction of random operands in the session of measurement went from 418 to 235 ms. A quotient of mostly zeros, of ones or of 32-bit digits can take longer than before, and a short divisor allocates more
  (section 79 of the performance log). The results, the costs and the failures are the same. `DivisionSuite` and the fuzz
  target `integer-division` compare them with `BigInteger`.
