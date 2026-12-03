### Changed

- A pull request records local preflight on the substantive change and can reuse passing results when its target
  advances. Integration and release branches require green checks on the current head and base. Each waiver of an
  outstanding local gate needs the owner's confirmation for that case. See [rebase validation](../CONTRIBUTING.md#rebase-validation).
