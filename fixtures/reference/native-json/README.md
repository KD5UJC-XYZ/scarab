<!-- SPDX-License-Identifier: Apache-2.0 -->
# Strict native JSON Values

The 356 original-byte cases call unmodified Aeson 2.2.5.0 `eitherDecodeStrict` in the pinned
reference image: 142 accepted and 214 refused. Every one of the 302 JSONTestSuite parsing inputs
in that exact package archive is included. The `y_`, `n_` and `i_` filename categories do not decide
expected behavior: the captured native result does. The remaining 54 source-derived controls cover
duplicate aliases, invalid original UTF-8/scalars in overwritten values, strict grammar/EOF,
Scientific exponent wrap and coefficient representation, Unicode key order, 20,000-level depth,
number end of input and a missing key after an object comma.
Each original upstream case retains its archive member (`sourceMember`) and original payload hash
(`sha256`) in the [case corpus](cases.jsonl.gz). The [provenance](provenance.json) records the archive
identity and the `upstream/` case-name mapping; the 302 identity records have one source of truth.
JSONTestSuite's [MIT license](JSONTestSuite-LICENSE) is retained without alteration.

Every accepted Value is observed by a complete flat event stream, avoiding deep recursive printing
or equality. Events retain every primitive, array order/length and native KeyMap iteration order.
The installed Aeson `ordered-keymap` flag is true: `KeyMap` uses `Map Key`, with `Key` deriving `Ord`
from `Text`. Product objects therefore traverse unsigned UTF-8 key order, including supplementary
characters; the Scala assertion does not sort observations. Every original value is validated
before first-wins duplicate collapse. Numbers retain the original Scientific coefficient and
signed-64 exponent, including zero and trailing decimal zeros, without normalization.

`NativeJsonSuite` compares all 356 native admission results and complete accepted Value event
streams on a small-stack thread. Native errors are retained and reproduced exactly by the portable
oracle; Scala's closed typed errors render the same text, and the suite compares all 214. On
2026-10-27 one temporary variant combining last-wins duplicate collapse
(`JsonObject.fromList(fields.reverse)`), UTF-16 code-unit key order (`String.compareTo`) and
`Scientific` normalization at parse failed 22 of the 356 cases; exact source restoration passes all
356. No original input is excluded or relabeled.

The node reads the genesis, checkpoints, topology and peer snapshot files through this primitive
(`AesonFile`, [#1572](https://github.com/KD5UJC-XYZ/scarab/issues/1572)); two more files the
reference reads with aeson, the Leios BLS key and a Haskell snapshot's metadata, still go through
circe's parser ([#1830](https://github.com/KD5UJC-XYZ/scarab/issues/1830),
[#1831](https://github.com/KD5UJC-XYZ/scarab/issues/1831)). The
[compatibility page](../../../docs/compatibility/native-genesis-start.md#json-files-read-as-aeson-reads-them-497-1572)
lists the files and where circe's parser would read them otherwise. It is separate from
json-stream's permissive incremental `InjectionFromFile` mechanism. Fuzzing checks crashes and
termination, not differential native conformance. [Replay instructions](../../../scripts/oracle/native-json/README.md).
