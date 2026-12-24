### Fixed (genesis start, #1832)

- With faults in two of the files a node starts from, the one reported is the one the reference reports: the Byron,
  Shelley, Alonzo, Conway and Dijkstra genesis files and then the checkpoints file are each read, checked against the
  configured hash and decoded before the next is opened. Refusals that are Scarab's own, such as a slot length that is
  not whole milliseconds, come after every file is read.
