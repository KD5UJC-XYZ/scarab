### Fixed (node, #1555)

- A topology's domain relay with a valid port is kept as written, a `.` appended, whatever its name, as
  the reference's `RelayAccessDomain (fullyQualified address) port` is; the reader is the same under
  every build. A name that is not a valid host name (`relay..example`, `relay_1.example`, a label over
  63 characters) no longer stops the start with `TopologyHost`, which goes: the start under 11.1 and
  Leios now goes on, as the reference's does (11.2's stops on its state layout before it reads the
  topology). As a local, public or bootstrap root it is looked up like any other: a name the resolver
  library refuses sends no query and fails, so a local root backs off (60, 125, 255, 515, then 900 s),
  and a public or bootstrap root adds no address. A local SRV root whose query is no valid name backs
  off the same way, where it was retried every 60 s as an empty answer.
- The roots are held as the reference's providers take them (`RelayAccessPoint`: an address, a
  domain or an SRV domain, in one list per group), not as host addresses with SRV names beside them.
  A local group's or the bootstrap peers' duplicate access point is looked up once; on a public root
  that two groups name, the first
  group's `advertise` is kept, and when lookups give one address the later name's (in the reference's
  order of names), over an address root's.
- A ledger or peer-snapshot domain relay is looked up whatever its name, instead of being dropped
  when it is not a host name, and a ledger name written as an IP address is looked up as a name, as
  the reference makes `RelayAccessDomain` of a pool's `SingleHostName`, instead of being dialled.
- The start's log line lists only the command line's `--peer` peers under `peer` and `peers`, so a
  start with a topology and no `--peer` shows none there, where both showed the topology's roots
  before; the topology's roots are in its `topology` field, as before.
- dns-4.2.0 and iproute-1.7.15 are recorded as what cardano-node 11.1.3, 11.2.1 and b9c1dbea all
  link, read from each release binary's unit ids.
