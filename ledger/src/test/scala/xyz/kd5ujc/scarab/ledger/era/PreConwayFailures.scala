// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import cats.data.NonEmptyList
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AllegraUtxo,
  AllegraUtxoPredFailure,
  AlonzoUtxoPredFailure,
  AlonzoUtxo,
  AlonzoUtxowPredFailure,
  BabbageUtxo,
  BabbageUtxoPredFailure,
  BabbageUtxowPredFailure,
  InjectShelleyUtxoFailure,
  InjectUtxoFailure,
  MaryUtxo,
  ShelleyDelegPredFailure,
  ShelleyDelegsPredFailure,
  ShelleyDelplPredFailure,
  ShelleyLedgerPredFailure,
  ShelleyPoolPredFailure,
  ShelleyPpupPredFailure,
  ShelleyUtxo,
  ShelleyUtxoPredFailure,
  ShelleyUtxowPredFailure,
  UtxoPredFailure
}
import xyz.kd5ujc.scarab.ledger.state.{Allegra, Alonzo, Babbage, Coin, EraTag, Mary, Shelley}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** How an era from Shelley to Babbage reports at its LEDGER the failures of the rules below it, at
  * the 11.1 build, for the suites that write a refusal out apart from the rules: Shelley's UTXOW
  * failures (`ShelleyInAlonzoUtxowPredFailure` from Alonzo, inside Babbage's
  * `AlonzoInBabbageUtxowPredFailure`), the era's UTXO failures, Shelley's UTXO failures as the era
  * injects them (`InjectRuleFailure "UTXO" ShelleyUtxoPredFailure`, by build), PPUP's
  * (`InjectRuleFailure "UTXO" ShelleyPpupPredFailure`), and DELEG's and POOL's through DELPL and
  * DELEGS; the era's value of an amount of lovelace alone; Allegra's UTXO failures as the eras from
  * Allegra inject them (none in Shelley, which has no such failure); and the era's failure of
  * outputs below their least lovelace, each with it, which Babbage's failure carries and the
  * others' do not (`OutputTooSmallUTxO`, `BabbageOutputTooSmallUTxO`).
  */
final class PreConwayFailures[E <: EraTag](
    val utxow: ShelleyUtxowPredFailure[E] => ShelleyLedgerPredFailure[E],
    val utxo: UtxoPredFailure[E] => ShelleyLedgerPredFailure[E],
    shelleyInjection: InjectShelleyUtxoFailure[E],
    ppupInjection: ShelleyPpupPredFailure[E] => UtxoPredFailure[E],
    val delpl: ShelleyDelplPredFailure[E] => ShelleyLedgerPredFailure[E],
    deleg0: ShelleyDelegPredFailure[E] => ShelleyDelplPredFailure[E],
    pool0: ShelleyPoolPredFailure[E] => ShelleyDelplPredFailure[E],
    val ada: BigInt => Value[E],
    val allegra: Option[AllegraUtxoPredFailure[E] => ShelleyLedgerPredFailure[E]],
    tooSmall: NonEmptyList[(TxOut[E], Coin)] => UtxoPredFailure[E]
):
  /** The era's failure of the outputs `outs`, each below its least lovelace. */
  def outputTooSmall(outs: NonEmptyList[(TxOut[E], Coin)]): ShelleyLedgerPredFailure[E] =
    utxo(tooSmall(outs))

  /** A failure of one of Shelley's UTXO predicates, as the era reports it. */
  def shelleyUtxo(f: ShelleyUtxoPredFailure[E]): ShelleyLedgerPredFailure[E] =
    utxo(shelleyInjection.injectFailure(f))

  /** A failure of PPUP, as the era reports it. */
  def ppup(f: ShelleyPpupPredFailure[E]): ShelleyLedgerPredFailure[E] = utxo(ppupInjection(f))

  /** A failure of DELEG, as the era reports it. */
  def deleg(f: ShelleyDelegPredFailure[E]): ShelleyLedgerPredFailure[E] = delpl(deleg0(f))

  /** A failure of POOL, as the era reports it. */
  def pool(f: ShelleyPoolPredFailure[E]): ShelleyLedgerPredFailure[E] = delpl(pool0(f))

object PreConwayFailures:
  def apply[E <: EraTag](using f: PreConwayFailures[E]): PreConwayFailures[E] = f

  private val build = ReferenceBuild.Release11_1

  given shelley: PreConwayFailures[Shelley] = new PreConwayFailures[Shelley](
    f => ShelleyLedgerPredFailure.UtxowFailure[Shelley](f),
    u => ShelleyLedgerPredFailure.UtxowFailure[Shelley](ShelleyUtxowPredFailure.UtxoFailure(u)),
    ShelleyUtxo.injectShelleyFailure(build),
    InjectUtxoFailure.shelleyPpup.injectFailure,
    d => ShelleyLedgerPredFailure.DelegsFailure[Shelley](ShelleyDelegsPredFailure.DelplFailure(d)),
    ShelleyDelplPredFailure.DelegFailure[Shelley](_),
    ShelleyDelplPredFailure.PoolFailure[Shelley](_),
    AdaValue(_),
    None,
    outs => ShelleyUtxoPredFailure.OutputTooSmallUTxO(outs.map(_._1))
  )

  given allegra: PreConwayFailures[Allegra] = new PreConwayFailures[Allegra](
    f => ShelleyLedgerPredFailure.UtxowFailure[Allegra](f),
    u => ShelleyLedgerPredFailure.UtxowFailure[Allegra](ShelleyUtxowPredFailure.UtxoFailure(u)),
    AllegraUtxo.injectShelleyFailure(build),
    InjectUtxoFailure.allegraPpup.injectFailure,
    d => ShelleyLedgerPredFailure.DelegsFailure[Allegra](ShelleyDelegsPredFailure.DelplFailure(d)),
    ShelleyDelplPredFailure.DelegFailure[Allegra](_),
    ShelleyDelplPredFailure.PoolFailure[Allegra](_),
    AdaValue(_),
    Some(a =>
      ShelleyLedgerPredFailure.UtxowFailure[Allegra](
        ShelleyUtxowPredFailure.UtxoFailure(InjectUtxoFailure.allegra.injectFailure(a))
      )
    ),
    outs => AllegraUtxoPredFailure.OutputTooSmallUTxO(outs.map(_._1))
  )

  given mary: PreConwayFailures[Mary] = new PreConwayFailures[Mary](
    f => ShelleyLedgerPredFailure.UtxowFailure[Mary](f),
    u => ShelleyLedgerPredFailure.UtxowFailure[Mary](ShelleyUtxowPredFailure.UtxoFailure(u)),
    MaryUtxo.injectShelleyFailure(build),
    InjectUtxoFailure.maryPpup.injectFailure,
    d => ShelleyLedgerPredFailure.DelegsFailure[Mary](ShelleyDelegsPredFailure.DelplFailure(d)),
    ShelleyDelplPredFailure.DelegFailure[Mary](_),
    ShelleyDelplPredFailure.PoolFailure[Mary](_),
    MultiAssetValue.ofAda(_),
    Some(a =>
      ShelleyLedgerPredFailure.UtxowFailure[Mary](
        ShelleyUtxowPredFailure.UtxoFailure(InjectUtxoFailure.mary.injectFailure(a))
      )
    ),
    outs => AllegraUtxoPredFailure.OutputTooSmallUTxO(outs.map(_._1))
  )

  given alonzo: PreConwayFailures[Alonzo] = new PreConwayFailures[Alonzo](
    f =>
      ShelleyLedgerPredFailure.UtxowFailure[Alonzo](
        AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(f)
      ),
    u =>
      ShelleyLedgerPredFailure.UtxowFailure[Alonzo](
        AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(
          ShelleyUtxowPredFailure.UtxoFailure(u)
        )
      ),
    AlonzoUtxo.injectShelleyFailure(build),
    InjectUtxoFailure.alonzoPpup.injectFailure,
    d => ShelleyLedgerPredFailure.DelegsFailure[Alonzo](ShelleyDelegsPredFailure.DelplFailure(d)),
    ShelleyDelplPredFailure.DelegFailure[Alonzo](_),
    ShelleyDelplPredFailure.PoolFailure[Alonzo](_),
    MultiAssetValue.ofAda(_),
    Some(a =>
      ShelleyLedgerPredFailure.UtxowFailure[Alonzo](
        AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(
          ShelleyUtxowPredFailure.UtxoFailure(InjectUtxoFailure.alonzoAllegra.injectFailure(a))
        )
      )
    ),
    outs => AlonzoUtxoPredFailure.OutputTooSmallUTxO(outs.map(_._1))
  )

  given babbage: PreConwayFailures[Babbage] = new PreConwayFailures[Babbage](
    f =>
      ShelleyLedgerPredFailure.UtxowFailure[Babbage](
        BabbageUtxowPredFailure.AlonzoInBabbageUtxowPredFailure(
          AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(f)
        )
      ),
    u => ShelleyLedgerPredFailure.UtxowFailure[Babbage](BabbageUtxowPredFailure.UtxoFailure(u)),
    BabbageUtxo.injectShelleyFailure(build),
    InjectUtxoFailure.babbagePpup.injectFailure,
    d => ShelleyLedgerPredFailure.DelegsFailure[Babbage](ShelleyDelegsPredFailure.DelplFailure(d)),
    ShelleyDelplPredFailure.DelegFailure[Babbage](_),
    ShelleyDelplPredFailure.PoolFailure[Babbage](_),
    MultiAssetValue.ofAda(_),
    Some(a =>
      ShelleyLedgerPredFailure.UtxowFailure[Babbage](
        BabbageUtxowPredFailure.UtxoFailure(InjectUtxoFailure.babbageAllegra.injectFailure(a))
      )
    ),
    outs => BabbageUtxoPredFailure.BabbageOutputTooSmallUTxO(outs)
  )
