### Added (era types, #85)

- Allegra and Mary have their transactions on the era types: the body the two eras share, with its validity
  interval and, at Mary, what it mints; their certificates, Shelley's; their witness sets, Shelley's with their
  time-lock scripts; their auxiliary data, metadata and native scripts in either of its two forms; the whole
  transaction, each with the class instances of its family; and their block bodies, Shelley's. Each is read from
  the bytes it arrived as and keeps them, so a transaction's id, its size and its witnesses' key hashes are those of
  the flat decoder.
- Each reader accepts and refuses what the flat decoder does on every recorded Allegra and Mary transaction and
  block, on the reference's decoder corpora and on its historical auxiliary data, and reads the keys of a body or
  witness set in the order they are written. The refusals' diagnostics, and which refusal a block gives when several
  of its parts are refused, are not yet the reference's; #85 tracks both.
- Shelley's witness-set reader is now written once for Shelley, Allegra and Mary, as the reference writes it.
- None of this is wired into the node yet: Allegra and Mary blocks still run on the flat rules.
