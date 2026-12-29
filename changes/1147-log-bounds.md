### Fixed (logging, #1147)
- **The log file's close at the end of a run is waited for at most 1 second**, so a file system that stops answering
  does not keep the process from its end. A close that fails within it is reported as before.
