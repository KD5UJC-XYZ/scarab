// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.mempool

import scala.concurrent.duration.Duration
import xyz.kd5ujc.scarab.ledger.Block
import xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra
import xyz.kd5ujc.scarab.ledger.state.{EraTag, NewEpochState}

/** Pools' ledgers of the eras from Shelley to Babbage for the suites, and transactions held in them
  * as if validated (`unsafeMakeValidatedTx`, which the reference keeps for tests).
  */
object EarlierPools:
  /** The pool's ledger of `era` of the new-epoch state `nes`. */
  def ledger[E <: EraTag](era: LedgerMempoolEra[E], nes: NewEpochState[E]): EarlierPoolLedger[E] =
    EarlierPoolLedger
      .of(era, nes)
      .fold(e => munit.Assertions.fail(s"the parameters do not read into $era's: $e"), identity)

  extension [E <: EraTag](l: EarlierPoolLedger[E])
    /** `parts` read by the ledger's era's decoders in its layout. */
    def readOf(parts: Block.Transaction): EarlierRead[E] =
      EarlierRead
        .of(l.eraOf, parts, l.layout)
        .fold(e => munit.Assertions.fail(s"the era's decoders refuse the parts: $e"), identity)

    /** `read` held as if validated in this ledger at `env` 's slot, whatever the rules make of it.
      */
    def heldAsValidated(read: EarlierRead[E], env: EarlierPoolEnv): EarlierAdmitted[E] =
      val run = l.eraOf.run
      EarlierAdmitted(
        read,
        run
          .unsafeMakeValidatedTx(
            env.judging,
            run.mkMempoolEnv(env.slot, l.pp, l.account),
            l.ls,
            read.tx
          )
          .fold(d => munit.Assertions.fail(s"a stored output the era cannot read: $d"), identity)
      )

    /** The transaction of `parts` held in a pool of this ledger with `ticket`, as if validated at
      * the slot after `tipSlot`.
      */
    def entry(parts: Block.Transaction, ticket: Long, env: MempoolEnv, tipSlot: BigInt): Entry =
      Entry(
        Held.InEarlier(heldAsValidated(readOf(parts), EarlierPoolEnv.of(env, tipSlot + 1, l.era))),
        ticket,
        0L,
        Duration.Zero
      )
