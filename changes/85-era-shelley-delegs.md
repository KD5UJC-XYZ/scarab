### Added (era types, #85)

- Shelley's certificate rules (DELEGS, DELPL, DELEG and POOL) for Shelley, Allegra and Mary on the era types,
  with each era's failure families, injections and embeddings as the reference declares them. They are held to
  the flat rules on crafted cases at each era's protocol version and at each version gate's edge, and on the
  certificates the era-walking captures hold. Against the reference's recorded refusals, a case refused by
  DELEG and POOL alone matches the reference's bytes, and in a case other rules refuse too, DELEGS's failures
  are the reference's constructors and values. Nothing in the node runs them yet; the flat rules still apply
  these eras' blocks.
