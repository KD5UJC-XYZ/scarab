### Fixed (node, #1158)

- A failing `--dump-state` write (such as an unwritable dump directory or full disk) or dumper defect no longer escapes through `MirrorRules` into `Follower.judge` as `BlockNoVerdict.Defect`, which previously withheld valid blocks and retried them indefinitely. `StateDump.Dumper` now isolates diagnostic dump failures into `StateDump.Failure`, logs `Node.StateDumpNotWritten` (`Warning`), and lets valid blocks be adopted with no `NoVerdict` recorded, while keeping `StorageError` from the backing `UtxoStore` raised through `Raise[F, StorageError]`.
