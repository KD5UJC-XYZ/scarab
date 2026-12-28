### Changed (pool tooling, #1404)
- **The KES rotation driver's default `--cli-image` is named by digest**
  (`ghcr.io/intersectmbo/cardano-node:11.1.3@sha256:c526d01a...`), the image it was by tag. The driver never pulls, so a
  host whose image store does not know that digest (an image loaded from an archive, for example) must `docker pull` the
  reference once; until then each run that queries the node ends with exit status 3 and "No such image". A deployment that sets
  `ROTATE_KES_CLI_IMAGE` or `--cli-image` is unaffected.
