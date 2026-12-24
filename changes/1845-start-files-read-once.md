### Fixed (genesis start, #1845)

- At start the node reads each genesis file and the checkpoints file once, and decodes the bytes whose hash it
  checked. Before, it read each file again after the check, so a file replaced in between was used unchecked.
