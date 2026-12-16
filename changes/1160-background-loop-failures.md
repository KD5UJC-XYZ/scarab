### Fixed (node, #1160)

- A failure of a loop that runs beside the node now stops the node with a `fatal` line and its cause,
  instead of ending that loop unseen. The loops are the stall watchdog, the memory report
  (`--memory-report-seconds`), the resource sampler, the scheduling timer monitor and the block pool's
  attribution expiry. Before, the stall watchdog could die and later stalls were neither reported nor
  turned into the stall exit.
