### Fixed (a failed write of the Leios store while the node stops, #1690)

- A write of the Leios store that fails while the node stops, however it stops, is logged once with its cause, as a
  `fatal` line, and a run that ends by itself or on SIGINT exits with the storage failure's exit code. Before, it could
  end with 0, and on SIGTERM the cause was lost.
