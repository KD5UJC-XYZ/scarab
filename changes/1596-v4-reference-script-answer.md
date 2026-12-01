### Fixed (local queries, Leios testnet, #1596)

- A local UTxO query (`GetUTxOByAddress`, `GetUTxOByTxIn`, `GetUTxOWhole`) whose answer holds a Dijkstra output with
  a PlutusV4 reference script is answered, the script written as `#6.24([4, bytes])` as the Leios testnet build
  writes it. Scarab refused such an answer as out of range and closed the client's connection. The Leios testnet
  holds such outputs.
