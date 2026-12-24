### Changed (build, #1293)

- The binary format benchmarks are a program of `tools`, `FormatBench`, and no longer the skipped suite `FormatBenchSuite`. Run `tools/runMain xyz.kd5ujc.scarab.storage.FormatBench <Preview haskell db>`, or without an argument to leave out the Haskell index files, instead of `SCARAB_BENCH=1 SCARAB_K1_DB=<haskell db> storage/testOnly *FormatBenchSuite`.
