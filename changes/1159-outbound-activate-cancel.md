### Fixed (networking, #1159)

- `OutboundPeers.activate` now watches the supervised hot-session fiber alongside `started.get` and handles a
  children supervisor that was already shut down, completing any still-running hot protocol handles for that
  activation before closing the link. Previously, releasing a connection between `link.children.supervise` and
  `hotSession`'s first step cancelled the fiber before its `onCancel` finalizer could run, leaving `activate`
  blocked on `started.get` until shutdown.
