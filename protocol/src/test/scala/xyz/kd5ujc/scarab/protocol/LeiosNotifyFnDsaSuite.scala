// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import xyz.kd5ujc.scarab.codec.{Bytes, DomainError}
import xyz.kd5ujc.scarab.crypto.bls.{
  BlsError,
  DingoFnDsaVoteVectors as V,
  VoteScheme,
  VoteSignature
}

/** The votes of a network of FN-DSA-512 votes on LeiosNotify, as Dingo offers them: one vote a
  * `MsgLeiosVotes` (dingo 679bebd `ouroboros/leiosnotify.go:3239-3254`), its signature a CIP-0206
  * signature object, the offer of Dingo's vectors ([[V]]).
  */
class LeiosNotifyFnDsaSuite extends munit.FunSuite:
  private def reader(scheme: VoteScheme): LeiosNotify.AnnouncementReader =
    new LeiosNotify.AnnouncementReader:
      def read(header: HfcHeader): Either[DomainError, Unit] = Right(())
      override def voteScheme: VoteScheme = scheme

  test("Dingo's offer of one FN-DSA-512 vote is read whole on such a network, and written alike") {
    V.votes.foreach { v =>
      LeiosNotify.decodePrefix(LeiosNotify.State.Busy, v.offer)(using
        reader(VoteScheme.FnDsa512)
      ) match
        case Right((m @ LeiosNotify.Message.Votes(Vector(vote), Vector(raw)), used)) =>
          assertEquals(used, v.offer.size)
          assertEquals(raw, v.voteCbor)
          assertEquals(vote.voter.index, v.voter)
          assertEquals(vote.announcingRbHash.bytes, v.rbHash)
          assertEquals(vote.signature.bytes, v.signature)
          assert(
            vote.signature match
              case VoteSignature.Pq(_)  => true
              case VoteSignature.Bls(_) => false
          )
          assertEquals(LeiosNotify.encode(m), Right(v.offer))
        case other => fail(s"voter ${v.voter}: $other")
    }
  }

  test("a network of BLS votes refuses the FN-DSA-512 vote as a BLS signature") {
    val v = V.votes.head
    LeiosNotify.decodePrefix(LeiosNotify.State.Busy, v.offer)(using reader(VoteScheme.Bls)) match
      case Left(LeiosWireError.BadVote(0, _: BlsError)) => ()
      case other                                        => fail(other.toString)
  }

  test("sixteen FN-DSA-512 votes, the most a message holds, fit the reply's 65,535 bytes") {
    val v = V.votes.head
    // [7, [vote x 16]]: the array heads, then the votes
    val message = Bytes.wrap(Array[Byte](0x82.toByte, 0x07, 0x90.toByte)) ++
      Vector.fill(LeiosNotify.MaxVotesPerMessage)(v.voteCbor).reduce(_ ++ _)
    assert(message.size < 65535, s"${message.size} bytes")
    LeiosNotify.decodePrefix(LeiosNotify.State.Busy, message)(using
      reader(VoteScheme.FnDsa512)
    ) match
      case Right((LeiosNotify.Message.Votes(votes, _), used)) =>
        assertEquals((votes.size, used), (LeiosNotify.MaxVotesPerMessage, message.size))
      case other => fail(other.toString)
  }
