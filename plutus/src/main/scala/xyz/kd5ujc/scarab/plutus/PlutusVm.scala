// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus

import xyz.kd5ujc.scarab.codec.DomainError

/** Unknown `--plutus-vm` value. */
final case class UnknownPlutusVm(value: String) extends DomainError:
  def message: String = s"unknown Plutus VM '$value' (choose scarab or scalus)"

/** The Plutus evaluator chosen for a node run (`--plutus-vm`, ADR 0027 amendment of 2026-12-14). */
enum PlutusVm(val name: String):
  case Scarab extends PlutusVm("scarab")
  case Scalus extends PlutusVm("scalus")

object PlutusVm:
  val Default: PlutusVm = PlutusVm.Scarab

  private val byName: Map[String, PlutusVm] = values.map(v => v.name -> v).toMap

  def parse(value: String): Either[UnknownPlutusVm, PlutusVm] =
    byName.get(value).toRight(UnknownPlutusVm(value))
