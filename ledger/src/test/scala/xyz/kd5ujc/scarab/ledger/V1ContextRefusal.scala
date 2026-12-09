// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

/** What the reference's recorded refusal of a V1-context submission
  * (`fixtures/reference/v1-context`, the text the reference node gave) names: the context error, or
  * a disagreement between the validity flag and the scripts' outcome. Read by `V1ContextSuite` and
  * the node's `PreConwayBbodySuite`.
  */
object V1ContextRefusal:
  /** The context error the refusal `text` of the submission `c` names, if it names one. */
  def translation(c: PlutusCase, text: String): Option[TranslationError] =
    val inputSource = (c.spent.keys ++ c.references.keys)
      .find { in =>
        text.contains(in.id.hex) && text.contains(s"unTxIx = ${in.index}")
      }
      .map(TxOutSource.TxOutFromInput(_))
    val outputSource = "TxOutFromOutput.*?unTxIx = ([0-9]+)".r
      .findFirstMatchIn(text)
      .map(m => TxOutSource.TxOutFromOutput(m.group(1).toInt))
    val source = inputSource.orElse(outputSource)
    if text.contains("ReferenceInputsNotSupported") then
      val refs =
        if c.protocolMajor >= 9 then c.conwayTx.body.referenceInputs.toSet
        else c.babbageTx.body.referenceInputs.toSet
      Some(TranslationError.ReferenceInputsNotSupported(refs))
    else
      source.flatMap { from =>
        Vector(
          "InlineDatumsNotSupported" -> TranslationError.InlineDatumsNotSupported(from),
          "ByronTxOutInContext" -> TranslationError.ByronTxOutInContext(from),
          "ReferenceScriptsNotSupported" -> TranslationError.ReferenceScriptsNotSupported(from)
        ).collectFirst { case (name, error) if text.contains(name) => error }
      }

  /** Whether the refusal `text` is a disagreement between the flag and the scripts' outcome. */
  def mismatch(text: String): Boolean = text.contains("ValidationTagMismatch")
