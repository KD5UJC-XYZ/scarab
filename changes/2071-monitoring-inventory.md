### Fixed (monitoring, #2071)

- `PoolNodeMetricsMissing` and `HostMetricsMissing` no longer stop by themselves 7 days after a node or host went
  silent. They test against an inventory of the nodes and hosts the deployment expects to report,
  `server/prometheus/rules/inventory.yml` (`scarab_inventory_node{host, container, role}` and
  `scarab_inventory_host{host}`, recorded series of value 1), and a listed node or host fires for as long as it is
  listed and silent; taking one out of service is removing its entry. A node not listed keeps the 7-day inference, and
  the new warnings `NodeNotInInventory` and `HostNotInInventory` name a node with a role or a host that reports
  without an entry. A node that reports with another role than its entry's counts as missing.
- The Alertmanager example holds back a node's alerts only while that node (same host and container) is down or
  missing, not those of the other nodes of its host, which a listed node gone for good would otherwise silence. An
  inhibiting alert must carry a host: one without, from a series pushed without the agent's host label, held back
  every alert without a host too. A server's own `alertmanager.yml` keeps its inhibition until the operator changes it.
