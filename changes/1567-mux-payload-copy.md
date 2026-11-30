### Changed (network performance, #1567)

- A received frame's payload is joined from its read chunks with one array copy, as `protocol/Mux` joins them, instead of through a boxed `Vector[Byte]`: under the Leios testnet's transaction load this path was the largest single allocation site of the node (8.4% of allocation in the windows where it adopted blocks late).
