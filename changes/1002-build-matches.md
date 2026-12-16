### Changed (reference build 11.2, #1002)

- Every place where Scarab's behaviour differs between reference builds names each build it applies to, so a
  build added later must choose at each place, and a re-pin of one build has a list of every place that names it
  to read; the compiler (the wart `BuildMatches`, design rule REF-9) refuses, by type, an equality test with a
  build, a lookup of one in a collection, a build's `ordinal`, a wildcard arm in a match that names a build and a
  partial or `@unchecked` match that names one. No behaviour changes under any build.
