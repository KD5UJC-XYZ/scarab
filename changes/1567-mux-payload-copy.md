### Changed (network performance, #1567)

- A received frame's payload is joined from its read chunks with one array copy, as `protocol/Mux` joins them, instead of through a boxed `Vector[Byte]`: in the windows where the node adopted blocks late under the Leios testnet's transaction load, its profile attributed 7.7% of allocation to this path. Each payload byte is now copied at most once.
