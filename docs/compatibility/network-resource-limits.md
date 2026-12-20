<!-- SPDX-License-Identifier: Apache-2.0 -->
# Network resource limits (G5)

Part of the [compatibility matrix](../compatibility.md); the register entry is `network-resource-limits` in [compatibility.json](../data/compatibility.json). The three sections below are the cells of the former matrix row, with what #1813 added.

## Status as recorded

implemented: per-state byte/time bounds, byte-counted nonblocking ingress, finite64-message egress queue, absolute partial-SDU/write deadlines and finite TxSubmission credit10; completed decodes cannot bypass byte limits; closed mux framing/limit errors retain their payloads through the network and node (#82)

Under the Leios build the ingress limits are rc-2026w51's, one for each side of a mini-protocol, each SDU's header counted, and data for an initiator that is not running ends the connection (#1813), as the `11.2` build has cardano-node 11.2.4's (#1002).

## Evidence

`IngressLimitsSuite`, `MuxSuite`: every limit of the Leios build by side, each but the two of tens of megabytes held to the byte, and the idle initiator (#1813).

`MuxDeadlinesSuite`, `TxSubmissionLimitsSuite`, `MuxSuite`, `ClientSuite`, `ServerSuite`, `PeerSuite`: deterministic slow-loris, writer/batch/handshake timeouts, cancellation, hostile generated request sequences, original-defect attribution, precise mux field/EOF/limit errors and preserved setup/write/framing causes with the existing node policy; required full check/fuzz/private soak/relay evidence below

## Explicitly unchecked or unconfirmed

[Reference matrix and explicit local profiles](../design/network-limits.md): native peer-trust/per-state MustReply deadlines, local Init/Idle deadlines and eight-item/524400-byte Conway TxSubmission profile; no new public run. Broader independent ownership/attribution follow-ups remain #180
