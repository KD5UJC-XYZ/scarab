// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

/** The suites of this package read key files as a network without the post-quantum setting does,
  * unless one gives its own [[PoolKeys]].
  */
given classicalPoolKeys: PoolKeys = PoolKeys.Classical
