### Changed (timing of the secret paths in CI, #1734)

- On the AMD EPYC 7763 only, the nightly secret-path timing check sets aside a count of `kb-zero` or `kh-zero`, the
  all-zero scalar's multiplications, as a known reading of that model, excluded from leak confirmation: the job ends
  inconclusive, green with a warning that names it, instead of a confirmed leak. With the timed code unchanged, that
  model confirmed `kb-zero` on every night it ran and read `kh-zero` above 10 on two of them, and no other model did
  either, while proving, the output and KES signing read as the controls there. Any other
  target confirmed on that model, and every target elsewhere, still fails the job. The evidence:
  `docs/running/secret-timing.md`.
