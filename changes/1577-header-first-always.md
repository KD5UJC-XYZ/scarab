### Removed (header-first validation, #1577)
- **`--header-first` is removed: every ChainSync session validates the headers a peer announces before their blocks
  are fetched (G6), in Praos and Genesis mode and under every reference build.** The reference has no block-only
  mode; `--header-first off` was Scarab's own, kept since G6 (#36). The default was already `on`, so a node started
  without the flag behaves as before. A command line that still passes the flag, with `on` or `off`, is refused at
  start as an unknown flag, with the usage, as any unknown flag is. The start-up refusal of `--header-first off`
  under the Leios build (`HeaderFirstRequired`, #54) goes with it.
