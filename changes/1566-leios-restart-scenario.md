### Added (devnet, #1566)

- `leios-traffic --follow --follow-restart` restarts the Scala follower with its endorser-block store removed while a certifying block it holds is still within k blocks of its tip, the state of a node whose host stopped before it fetched an endorser block, and passes only when the start parks that block, forgets it, fetches it and its endorser block's closure again and the follower reaches the cluster's chain with an equal ledger state. A build without the Leios Recovery Path stays parked and fails it.
