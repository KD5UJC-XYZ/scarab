### Fixed (configuration, #1572)

- The Shelley, Alonzo, Conway and Dijkstra genesis files, the checkpoints file, the topology file and the peer
  snapshot are read as the reference reads them, with aeson's grammar: of a key written twice in an object the
  first value is kept, not the last; invalid UTF-8 and an escaped unpaired surrogate are refused with the
  reference's message; nesting of any depth is read; a number keeps its coefficient and exponent as aeson reads
  them. A file that is not JSON is reported in the reference's words (`... is not JSON: <aeson's message>`; for
  the peer snapshot's ignored-snapshot warning, `Cardano.Node.Configuration.TopologyP2P.readPeerSnapshotFile:
  <aeson's message>`), and a refusal that shows the JSON value it refused shows its first 80 characters, however
  deep or wide the value is.
- An Alonzo genesis cost-model key is read as aeson's `FromJSONKey Word8` reads it: `09`, `+9`, `9.0` and
  `0e-3000000000` are keys like `9` and `0`, and of two keys that read as one language the first in key order is
  kept.
- A guard (`scripts/check_json_readers.py`, design rule REF-10) refuses circe's parser in main code outside a
  list of the files the reference does not read with aeson and of those not moved yet, each with its issue.
