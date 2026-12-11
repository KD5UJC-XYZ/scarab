### Changed (Leios forging, #1380)

- A certifying block's certified closure is applied ahead of the slot it is forged in: under the Leios build the slot's preparation applies it on the tip before the slot begins, and a block that certifies without a preparation applies none and carries no transaction (#1689). Before, the forger decoded and applied the closure inside the slot it led.
