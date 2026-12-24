### Fixed (ledger snapshot import, #1831)

- `import-ledger-snapshot` and `import-mithril` read a Haskell snapshot's `meta` file as the reference reads it with
  aeson: of a repeated key the first value counts, and a file with invalid UTF-8 is refused. The
  refusal of a `meta` file shows at most the first characters of a value of it.
