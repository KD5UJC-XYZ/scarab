### Fixed (Leios, #1688)

- `import-haskell-db` forces the imported endorser blocks to disk before they replace the previous store, so that a
  power loss after it cannot leave blocks without their endorser blocks.
- A Leios store of another version is refused as `UnknownFormat`, whatever its column families, and an import no longer
  replaces one.
