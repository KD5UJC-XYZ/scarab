### Added (monitoring, #1664)

- The monitoring server's Prometheus also reads the operator's own scrape jobs, from `prometheus/scrape.d/*.yml` on
  the server (`scrape_config_files`). `deploy.sh server` creates that directory empty and never ships into it, as it
  already keeps `.env` and the receivers, so jobs kept there survive every redeploy. Jobs added by hand to the
  server's `prometheus.yml` are not carried over: move them into a `scrape.d/` file before the first deploy of this
  version. `deploy.sh server` refuses to replace a `prometheus.yml` that holds jobs no version of the repository's has
  and `scrape.d/` does not hold, comparing the job names of the parsed documents, and stops when it cannot read or
  parse one of them (`DEPLOY_DROP_JOBS=1` skips the check). The README states the naming rule under which
  privately added rules, rule tests and dashboards also survive a redeploy.

### Fixed (monitoring, #1664)

- `deploy.sh server` tells Prometheus of the files it copied: a reload for rules and scrape jobs, and a restart when
  `prometheus.yml` changed, since that file is mounted on its own and the copy replaces it, which left the running
  container reading the old one. Before, a redeploy's rules took effect only at the container's next restart.
- `deploy.sh` ships the checkout's tracked files only (`git ls-files`): an untracked local file at the path of an
  operator's own rule, rule test or dashboard on the server no longer replaces it.
- `deploy.sh` refuses, before any ssh call, an argument that the remote shell, root on the server, would read as more
  than one plain word (a space, a quote, a metacharacter, a leading dash).
