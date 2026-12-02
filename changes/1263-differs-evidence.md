### Changed (correspondence map, #1263)

- `scripts/check_correspondence.py` refuses an evidence suite of a `structure: differs` entry that no contract of
  `docs/data/test-coverage-register.json` binds: a covered or bounded native-parity, reference-non-result or
  known-divergence entry that names the suite's file and the corpus, oracle or running node it compares with, which
  the suite's file names, itself or through one helper the contract names; in a file that defines several suites,
  only those the contract's text names. An Optimisation's equivalence suite is bound by an `equivalence` contract
  that also names, besides the equivalence suite's own files, the file through which a comparison contract binds a
  reference suite of the same entry. The register gains 24 such comparison contracts.
- The suites that differing entries name and that no contract binds yet are listed in
  `docs/data/correspondence/_evidence-baseline.json`, which, once written, only shrinks; the sweeps that follow, one
  per area, register their contracts or drop them from the entries' evidence.
- An approved Deviation whose structure differs and that no suite compares with the reference stays a Deviation
  and links the issue of its missing comparison in a new entry field, `gap`; the guard admits such a Deviation
  without evidence only then.
