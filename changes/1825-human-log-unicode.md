### Fixed (logging, #1825)

- The human log format (`--log-stdout human`, `--log-stderr human`, `--log-file-format human`) now also quotes and
  escapes a field name or string value through Haskell's `show` (`HaskellShow.text`) when it holds a Unicode format
  character (`Cf`, including bidirectional overrides U+202A–U+202E, isolates U+2066–U+2069 and supplementary-plane
  format controls) or a Unicode line or paragraph separator (`Zl` U+2028, `Zp` U+2029), matching the reference's
  `show`-based human traces. Unrouted stderr fallback lines written by `LibraryLogs` before the log opens or after it
  closes use the same escaping. Strings without control, format or separator characters continue to render unchanged.
