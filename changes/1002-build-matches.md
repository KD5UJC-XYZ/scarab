### Changed (reference build 11.2, #1002)

- Every place where Scarab's behaviour differs between reference builds names each build it applies to, so a
  build added later must choose at each place, and a re-pin of one build has a list of every place that names it
  to read; a guard (`scripts/check_build_matches.py`, design
  rule REF-9) refuses the former equality tests. No behaviour changes under any build.
