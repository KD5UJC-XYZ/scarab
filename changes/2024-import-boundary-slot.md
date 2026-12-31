### Fixed (storage, #2024)

- `import-haskell-db` refuses a Shelley block in the slot of the Byron boundary block before it, as the import of a
  Scalus database and the chain of recent blocks do. Only a Byron main block shares that slot. No chain
  the reference accepts is affected.
