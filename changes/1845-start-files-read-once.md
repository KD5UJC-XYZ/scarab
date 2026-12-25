### Fixed (genesis start, #1845)

- At start the node reads the file configured for each genesis role once, and decodes the bytes whose hash it checked.
  Before, it read the Shelley, Alonzo, Conway and Dijkstra genesis files again after the check and decoded that second
  read unchecked, so a file replaced in between was used without its hash being checked.
