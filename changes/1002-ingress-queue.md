### Changed (network: ingress queue, #1002)

- A mini-protocol's ingress queue merges short payloads as they arrive, as network-mux 1.2.0.0 (cardano-node 11.2.4)
  does, under every reference build; it also merges those left when the queue is read. The queue's limits and
  the bytes a mini-protocol reads are unchanged.
