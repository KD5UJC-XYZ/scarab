### Added (logging, #1742)

- A third log format, `cardano` (`--log-stdout`, `--log-stderr`, `--log-file-format`), writes each line in the
  reference's machine format: `at`, `ns`, `data`, `sev`, `thread` and `host`, which the reference's evaluation tools
  read (`locli`, the Leios feasibility instruments).
  - The forging loop's lines are written under the reference's `Forge.Loop.*` namespaces, with its `kind`.
  - Every other line is written under `Scarab.<Area>.<Kind>` until it is aligned with the reference's.
  - In every format a line's time is now read when the line is emitted, not once it holds the log's lock, as the
    reference reads it; the libraries' lines and `cpuStarvation` are stamped when the log's dispatcher runs them.
  - The JSON format stays the default for now. ADR 0014 is amended: the reference's format is to become the
    node's own.
