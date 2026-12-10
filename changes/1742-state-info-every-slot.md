### Changed (forging, #1742)

- A slot not led logs `stateInfo` between `startLeadershipCheck` and `nodeNotLeader`, in every slot whose checks reach
  the KES key's update, as the reference writes `Forge.StateInfo` every time it updates the forge state. A slot
  refused before the key logs no `stateInfo`, the first slot of a KES period included. Before, `stateInfo` came only
  at a KES period change and near the key's expiry.
