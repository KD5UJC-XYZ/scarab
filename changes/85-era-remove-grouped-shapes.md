<!-- SPDX-License-Identifier: Apache-2.0 -->
### Changed

- Removed the grouped shape witnesses (`ShelleyShapes`, `ConwayShapes`, `EraShape`, `GovShape`, `FlatGov`, and `ShelleyBasedEra.{shapes, cert, accounts, instantStake, gov, stashedAvvm}`) from `Eras.scala` in favour of exhaustive per-era `ShelleyBasedEra[E]` matches and the per-era `EmptyGov[E]` type class (#85, stage 5 slice 13d).
