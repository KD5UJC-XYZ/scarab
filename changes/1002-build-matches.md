### Changed (reference build 11.2, #1002)

- Every place where Scarab's behaviour differs between reference builds names each build it applies to, so a
  build added or re-pinned later must choose at each place; a guard (`scripts/check_build_matches.py`, design
  rule REF-9) refuses the former equality tests. No behaviour changes under any build.
