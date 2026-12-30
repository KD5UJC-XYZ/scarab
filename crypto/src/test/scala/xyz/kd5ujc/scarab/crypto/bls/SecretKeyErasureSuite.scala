// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.bls

import supranational.blst.SecretKey as BlstSecretKey
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.*

/** What the erasure of a BLS secret key covers (#1401): its own scalar, and the storage of the key
  * the binding is lent for a use.
  */
class SecretKeyErasureSuite extends munit.FunSuite:

  private val zero = Bytes.wrap(new Array[Byte](SecretKey.size))
  private val message = Bytes.fromArray("message".getBytes("UTF-8"))

  test("a forgotten key's scalar is zero, and it signs and derives nothing more") {
    val (sk, vk) = key(21)
    val signed = right(MinSig.sign(sk, message))
    assertEquals(MinSig.verify(vk, message, signed), Right(()))
    assert(!sk.isForgotten)
    sk.forget()
    assert(sk.isForgotten)
    assertEquals(sk.toBytes, zero)
    assertEquals(MinSig.sign(sk, message), Left(BlsError.KeyForgotten))
    assertEquals(MinSig.provePossession(sk), Left(BlsError.KeyForgotten))
    assertEquals(VerificationKey.derive(sk), Left(BlsError.KeyForgotten))
    assertEquals(sk.duplicate.map(_.toBytes), Left(BlsError.KeyForgotten))
  }

  test("a duplicate signs on once the key it was made of is forgotten, and the reverse") {
    val (first, vk) = key(22)
    val second = right(first.duplicate)
    val signed = right(MinSig.sign(first, message))
    first.forget()
    assertEquals(MinSig.sign(second, message), Right(signed))
    assertEquals(VerificationKey.derive(second), Right(vk))
    val third = right(second.duplicate)
    third.forget()
    assertEquals(MinSig.sign(second, message), Right(signed))
  }

  test("the binding's key holds the scalar during a use and zeros after it, on failure too") {
    val (sk, _) = key(23)
    val scalar = sk.toBytes
    val lent = right(sk.lent { key =>
      assertEquals(Bytes.wrap(key.to_bendian()), scalar)
      key
    })
    assertEquals(Bytes.wrap(lent.to_bendian()), zero)
    val seen = new java.util.concurrent.atomic.AtomicReference[Option[BlstSecretKey]](None)
    val failure = new RuntimeException("injected failure of the native library")
    assertEquals(
      sk.lent[Unit] { key =>
        seen.set(Some(key))
        throw failure
      },
      Left(BlsError.Backend(failure))
    )
    assertEquals(seen.get.map(key => Bytes.wrap(key.to_bendian())), Some(zero))
    assertEquals(sk.toBytes, scalar, "a use leaves the key as it was")
  }

  test("a key of a payload its caller erases keeps a scalar of its own") {
    val (sk, vk) = key(24)
    val payload = sk.toBytes.toArray
    val made = right(SecretKey.fromPayload(payload))
    java.util.Arrays.fill(payload, 0.toByte)
    assertEquals(VerificationKey.derive(made), Right(vk))
  }

  test("the scalars below the order are taken, and the order is not") {
    val order = hex("73eda753299d7d483339d80809a1d80553bda402fffe5bfeffffffff00000001")
    val last = hex("73eda753299d7d483339d80809a1d80553bda402fffe5bfeffffffff00000000")
    val one = hex("00" * 31 + "01")
    val above = hex("80" + "00" * 31)
    assertEquals(SecretKey.fromBytes(last).map(_.toBytes), Right(last))
    assertEquals(SecretKey.fromBytes(one).map(_.toBytes), Right(one))
    assertEquals(SecretKey.fromBytes(order).map(_.toBytes), Left(BlsError.InvalidScalar))
    assertEquals(SecretKey.fromBytes(above).map(_.toBytes), Left(BlsError.InvalidScalar))
  }
