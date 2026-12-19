// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.lane

/** The lane of a long-running component, a phantom type: the capabilities a component is given
  * depend on its lane ([ADR
  * 0029](../../../../../../../../../docs/adr/0029-lanes-the-critical-path-never-waits.md)). A lane
  * types the fiber that runs and the capabilities it is given, not a pure value it computes with.
  */
sealed trait Lane

object Lane:
  /** Forging, Leios voting, the selection of the chain they extend and the node-to-node replies
    * with protocol deadlines: given only capabilities that never wait on anything outside the
    * node's memory ([[NonWaiting]]), and the catalogued must-deliver edges ([[MustDeliver]]).
    */
  sealed trait Critical extends Lane

  /** The mempool, transaction diffusion and the node-to-client protocols: any capability. */
  sealed trait Serving extends Lane

  /** Storage writes, the log's sinks, metrics, the HTTP endpoints and the maintenance loops: any
    * capability.
    */
  sealed trait Background extends Lane

/** A capability certified not to wait: on a pipe, a disk, a socket, a client or a fiber of a lower
  * lane. A type that extends it is a nominal capability of its own, whose constructors are private
  * to the package of its certified interpreter; the catalogue (`docs/data/lane-edges.json`) names
  * the suite of its non-waiting law, which `scripts/check_lanes.py` requires.
  */
trait NonWaiting

/** The capability of a must-deliver edge: a critical component that needs a lower lane's answer,
  * and waits for it. The one kind of critical capability that waits, so each is a nominal type of
  * its own, which only the node's wiring constructs, and has an entry in the catalogue
  * (`docs/data/lane-edges.json`) with its decision or a Gap's issue, which `scripts/check_lanes.py`
  * requires.
  */
trait MustDeliver
