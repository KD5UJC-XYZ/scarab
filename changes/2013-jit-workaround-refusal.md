### Changed (JVM options, #2013)

- **The node refuses to start on a JVM known to run without the JIT workaround of #1521.** On JDK 23 or later that is a
  JVM which says that `ReduceAllocationMerges` is on, or whose diagnostic options are locked, as with a plain `java`.
  It exits with status 1 before it opens a database, and the message names the two options to add. The launchers pass
  them, so only a node started with `java` by hand, from the fat JAR, or with `docker run --entrypoint java` changes:
  put `-XX:+UnlockDiagnosticVMOptions -XX:-ReduceAllocationMerges` before `-jar` or the main class.
  `--jit-workaround optional` starts such a node all the same, with the warning `jitWorkaroundMissing`, whose
  `reduceAllocationMerges` can now be `locked` too. A JVM that does not say (no HotSpot, or no `jdk.management`) still
  only gives the warning.
