<!-- SPDX-License-Identifier: Apache-2.0 -->
# Retained mutable state

Part of [Performance](../performance.md). The index is maintained by hand; the commands below re-derive its counts.

**Status**: An index of the mutation the main sources retain, one row per cluster, checked against the tree at commit `c93f09b` (2026-11-04). It is an index, not a measurement: the sections it links are the evidence, and the issues it names are where the evidence is missing.

[FUN-2](../design-rules.md#fun-2) allows imperative, side-effecting code only in performance-critical paths, with profiling or
benchmark evidence and a written reason for the specific path. It also names narrow exceptions that are
not performance claims at all: a third-party interface that requires the form, and key material that
must be erased in place. WartRemover enforces the default — it refuses `var`, `while`, `throw` and the
mutable collections in the main sources of every module — so a site that keeps mutation carries
`@SuppressWarnings(Array("org.wartremover.warts.<Wart>"))` on its smallest definition, with a comment
naming its measurement, its library contract, or why it is erased in place.

This page is the other half of that arrangement. For each cluster of retained declarations it answers
two questions: which section here measures the path, and if none does, which issue owns the missing
measurement or which contract makes the form unavoidable. A cluster with neither is a finding, not an
exemption.

## What the count is

The audit that produced this page counted 213 top-level `var` declarations in the main sources at
`7dfcded1` (2026-10-19), before WartRemover existed. It counts declarations rather than clusters, and
many of those declarations have since been converted: what is left is 89 declarations in 24 suppressed
definitions, across fifteen clusters in eight modules. Every one of them is under a suppression; none
is an unguarded site the compiler let through. The VRF secret path's cluster in the index below came after
that count (#1418).

The inventory, so that this page can be re-derived rather than trusted:

```
grep -rn --include=*.scala 'warts.Var' */src/main          # the suppressions that keep a var
grep -rn --include=*.scala -E '(^|\s)var\s+\w+' */src/main # the declarations themselves
```

A row's count is the declarations in that cluster. A cluster may keep several suppressions — one per
definition — because the rule asks for the smallest definition, not the smallest file.

Scope: this page covers the `Var` warts only. `While`, `MutableDataStructures` and `Throw` sit under
the same rule and are not indexed here, and `try`/`catch`/`finally` has its own register in
`docs/data/imperative-baseline.json`, written by `scripts/check_imperative.py`.

## The index

| Cluster | Module and file | `var` declarations (suppressions) | Why it is kept | Evidence |
|---|---|---:|---|---|
| `Bytes` hash and prefix caches | codec, `codec/src/main/scala/xyz/kd5ujc/scarab/codec/Bytes.scala` | 2 (2) | Computed on first use and kept, racy but idempotent as `String`'s hash: without them the decode of a real preprod state took 10 percent longer | [Section 49](memory-and-snapshots.md#49-reading-a-decoded-document-functional-against-imperative-navigation-sharing-and-caching-650) |
| The CBOR stack machine | codec, `codec/src/main/scala/xyz/kd5ujc/scarab/codec/Cbor.scala` | 18 (1) | The decoder's position, item count, record and open-container state, and the loops that read arguments, floats and strings; the same decode without mutation took 10.9 to 14.4 times as long and allocated 23 to 70 times as much | [Section 48](peers-and-network.md#48-the-cbor-decoder-functional-against-imperative-650) |
| The decoded-document index and its navigation | codec, `codec/src/main/scala/xyz/kd5ujc/scarab/codec/Document.scala` | 19 (5) | The index is written as the decoder reads; building the children as a list or with `Iterator.unfold` allocates 36 to 71 percent more and the two iterators 14 percent more, for no gain in time, and the detached-record item walk keeps the same form | [Section 48](peers-and-network.md#48-the-cbor-decoder-functional-against-imperative-650) for the index, [section 49](memory-and-snapshots.md#49-reading-a-decoded-document-functional-against-imperative-navigation-sharing-and-caching-650) for the walks |
| The interning table and its lookaside | codec, `codec/src/main/scala/xyz/kd5ujc/scarab/codec/Interns.scala` | 7 (2) | The last table found is a volatile field rather than an `AtomicReference` of an `Option`, which made a preprod decode 16 percent slower; the grow path is 1.67 times the time and 1.54 times the allocation without it | [Section 49](memory-and-snapshots.md#49-reading-a-decoded-document-functional-against-imperative-navigation-sharing-and-caching-650) |
| The mini-protocol reader cursor | protocol, `protocol/src/main/scala/xyz/kd5ujc/scarab/protocol/ProtocolWire.scala` | 20 (1) | A cursor over the input with `while` loops, and the state of the skip and the span it is in, recorded at each head so that a reader of a longer prefix resumes there, its open containers on an immutable stack; the functional walk of the same checks took 2.4 to 3.2 times as long and allocated 4 to 11 times as much on real blocks, and 1.4 to 2.4 times as long once the cursor resumed | [Section 45](peers-and-network.md#45-the-cbor-walk-of-the-mini-protocol-reader-functional-against-imperative-657), [section 60](peers-and-network.md#60-the-mini-protocol-reader-resumed-a-persistent-stack-in-its-cbor-walk) |
| The snapshot byte sink and source | storage, `storage/src/main/scala/xyz/kd5ujc/scarab/storage/Codec.scala` | 3 (2) | Every byte of a snapshot is written through the sink and read through the source; a functional form would thread the position through every codec. Not measured yet | Exemption: the measurement is [#662](https://github.com/KD5UJC-XYZ/scarab/issues/662) |
| The detached-record walk | ledger, `ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/DetachedRecords.scala` | 5 (1) | A loop over a stack of counts, once it was walked with a frame per item: that form made a deeply nested refused input allocate past the fuzz gate's bound (24 MiB plus 1,000 bytes per input byte by default, `allocLimit` in `fuzz/src/test/scala/xyz/kd5ujc/scarab/fuzz/Harness.scala`; the section does not give the figure) | [Section 53](peers-and-network.md#53-detached-recd-records-what-reading-them-costs-an-ordinary-decode-687) |
| The UTxO change scan | ledger, `ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/Utxo.scala` | 1 (1) | A loop with a builder over the diff; as a fold of the pair (taken, newest) it took 2.3 times as long with 4 times the allocation | [Section 51](memory-and-snapshots.md#51-the-ledgers-loops-functional-against-imperative-650) |
| The MemPack cursors | ledger, `ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/mempack/MemPack.scala` | 2 (2) | The packer's write position and the unpacker's read position, in the form the protocol reader's cursor is measured in; this path itself is not measured | Exemption: the measurement is [#674](https://github.com/KD5UJC-XYZ/scarab/issues/674), on the technique of [section 45](peers-and-network.md#45-the-cbor-walk-of-the-mini-protocol-reader-functional-against-imperative-657) |
| The sorted-state cursor | ledger, `ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/state/Shared.scala` | 1 (1) | The epoch boundary's walks are built on it, where they are 41 percent of the tick; a functional cursor threads its position through every walk, which is a different path from the one measured | [Section 16](era-rules.md#16-the-epoch-boundary-of-the-era-indexed-rules-made-fast-131) for the walk; the cursor's own measurement is [#674](https://github.com/KD5UJC-XYZ/scarab/issues/674) |
| The mux receive buffer | network, `network/src/main/scala/xyz/kd5ujc/scarab/network/ReceiveBuffer.scala` | 4 (1) | One array that doubles, instead of `held ++ more` copying the whole buffer on every appended read: a 64 MiB message fell from 10.1 s to 0.88 s, and 32 MiB from 1.88 s to 0.42 s | [Section 23, mux receive buffer](peers-and-network.md#23-mux-receive-buffer-356) |
| The Scalus budget spenders | plutus, plutus/src/main/scala/xyz/kd5ujc/scarab/plutus/ReferenceBudget.scala | 3 (2) | Scalus's `BudgetSpender` is a mutable callback of the machine, as the reference's spender is a counter array; the restricting spender also signals an exhausted budget only by throwing, which the machine stops on | [Section 44](plutus-budget-arithmetic.md#44-the-references-budget-arithmetic-in-the-evaluator-485) for the arithmetic; the callback contract for the form |
| The evaluation-local refusal log | plutus, plutus/src/main/scala/xyz/kd5ujc/scarab/plutus/ScalusEvaluator.scala | 1 (1) | `BuiltinRuntime.f` returns a `CekValue`, not an `Either`, and the machine catches callback exceptions into a `BuiltinError`: there is no failure-value path, so the typed refusal is kept here and signalled by the documented exception | Exemption: a library contract, not a performance claim |
| The KES signing key's period and forgotten flag | crypto, `crypto/src/main/scala/xyz/kd5ujc/scarab/crypto/kes/secret/Sum6Key.scala` | 2 (1) | The key evolves in place and zeroes the material of the periods it leaves, so that no copy of an earlier period's key survives: forward security, not speed; the flag is set with the zeroing of the key by `forget`, and both are read and written under the key's monitor (#1418) | Exemption: erased in place, which [FUN-2](../design-rules.md#fun-2) (d) allows without a measurement |
| The VRF secret path's working storage and key | crypto, `crypto/src/main/scala/xyz/kd5ujc/scarab/crypto/secret/Scratch.scala` and `crypto/src/main/scala/xyz/kd5ujc/scarab/crypto/vrf/secret/Draft03Key.scala` | 2 (2) | A scratch's arrays, zeroed in place when its computation ends, after which it hands none out; and the VRF key's forgotten flag, set with the zeroing of its seed under the key's monitor (#1418) | Exemption: erased in place, which [FUN-2](../design-rules.md#fun-2) (d) allows without a measurement |
| The integer product's transform | uplc, `uplc/src/main/scala/xyz/kd5ujc/scarab/uplc/builtin/core/NumberTheoreticTransform.scala` | 13 (6) | The number-theoretic transform of `multiplyInteger`'s large products works in place on arrays one call makes and drops: its loop counters, the chain of twiddle factors and the carry. The same transform with an immutable array a stage allocates a copy of its operands at every stage, and the transform exists to save the JDK's allocation (#1475) | [Section 72](rewards-and-evaluation.md#72-multiplyintegers-product-of-large-operands-pieces-and-a-number-theoretic-transform-1475) |
| The integer division on limbs | uplc, `uplc/src/main/scala/xyz/kd5ujc/scarab/uplc/builtin/core/Division.scala` | 7 (4) | The schoolbook division of the four division builtins takes multiples of the divisor from the dividend's limbs in place, on arrays one call makes and drops: its loop counters, the rest of a division by one limb, and the borrow and the carry of a step. `BigInteger`'s division, which it stands beside, works in place too, and the time is what it exists to save (#1403) | [Section 79](rewards-and-evaluation.md#79-validation-at-the-limits-each-builtin-at-a-transactions-and-a-blocks-budget-and-the-mempools-time-1403) |
| The models runtime writer | models, `models/src/main/scala/xyz/kd5ujc/scarab/models/runtime/Writer.scala` | 2 (1) | The buffer and its fill count that every encoder of the models runtime writes through; a functional writer would thread the output through every codec. Not measured yet | Exemption: the measurement is [#664](https://github.com/KD5UJC-XYZ/scarab/issues/664) |

Each row either cites a section that measures the path (or the walk the site belongs to) or names, in its
Evidence column, what stands in the place of a measurement: an open issue (#662, #674, #664) for a site
whose number is still missing, or a contract that is not a performance claim. No row borrows a section it
does not belong to — where a section measures the technique rather than the site, the row says so and
links the issue that owns the site's own number. When one of those measurements lands, its row moves from
an exemption to a section here, and the comment at the site gains the section number.

## Limitations

- **The numbers are the sections', not this page's.** They were taken on the builds and hosts those
  sections name, some of them months before this index; a row says where the evidence is, not that it
  still holds on today's tree. Re-measuring is a benchmark change, not a documentation one.
- **A count is not a census of cost.** A cluster with eighteen declarations is not eighteen times the
  code of one with a single declaration: the CBOR and document clusters are stack machines and walks
  whose declarations are the state of one loop each.
- **The six non-section rows are live gaps.** Nothing in CI checks that a suppressed site still has a
  measurement, so a new `var` with a plausible comment would pass review and this page would only
  notice if someone updated it. The rows are the record that the gap is known, not a guard.
- **Two sections are numbered 23.** The register numbers "Ledger peers at the Preview tip" and "Mux
  receive buffer" both as 23, so the row citing 23 names which one in its link text. The duplicate is in
  the log and in the headings, and is not this page's to renumber.
- **The index is per cluster, not per line.** A reader checking one declaration should read the
  suppression at its site, which names the section that covers it.
