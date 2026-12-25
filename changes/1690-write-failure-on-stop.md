### Fixed (a failed write of the Leios store while the node stops, #1690)

- A write of the Leios store that fails as the node stops by itself is no longer lost when the stop overtakes its
  report: the run ends with the storage failure's exit code. Before, it could end with 0.
- One that fails as the node stops on SIGTERM is logged with its cause, as a `fatal` line.
