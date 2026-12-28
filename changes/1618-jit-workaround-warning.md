### Added (JVM options, #1618)

- **The node warns at start when its JVM runs without the JIT workaround of #1521.** The line is
  `jitWorkaroundMissing` (`Node.JitWorkaroundMissing`, `Warning`), with the JVM's name and version, what it
  answered about `ReduceAllocationMerges` (`on` or `notReported`) and the two recommended options. It is written on JDK 23 and later unless the JVM itself says that `ReduceAllocationMerges` is off,
  so a later argument that turns it on again is seen too. The launchers pass the options and stay quiet; a node
  started with `java` by hand, from the fat JAR, or with `docker run --entrypoint java` was not told before. The
  fault is OpenJDK's JDK-8385993: compiled code can read a field as null, or silently as 0 or `false`.
