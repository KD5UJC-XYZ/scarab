### Added (devnet, #1630)

- `scripts/publish_devnet_compose.py` publishes a release's devnet Compose package, `ghcr.io/kd5ujc-xyz/scarab-devnet`
  with the tags `<version>` and `<version>-cluster`, on the manual release route. `publish` pins the release's Scarab
  image by digest in a second layer, refuses a version tag that holds other content, needs Docker Compose 2.40.1 or
  later (whose `publish` no longer reports manifests the registry refused as published), reads each tag back (its
  layers must be the files byte for byte), resolves each artifact by digest with both images pinned, writes the files
  as release assets for an older Compose and prints the owner's `cosign` signing and verification commands.
- `publish_devnet_compose.py check` runs the retrieval check of both artifacts by digest, and `alias` moves
  `<channel>` and `<channel>-cluster` only after a passed check at the digests the version tags hold, replacing
  another release's artifact only when `--expect` names it.
- `scripts/devnet_compose_check.py --oci <file>=oci://<repository>@<digest>` runs a published artifact instead of
  the checkout's file.
- docs/running/devnet-compose.md says how to run the devnet from a release
  (`docker compose -f oci://ghcr.io/kd5ujc-xyz/scarab-devnet:alpha up`, Docker Compose 2.34.0 or later, or the
  release's files), from the first release that publishes the package.
