### Added (monitoring, #2072)

- The monitoring server's Prometheus scrapes its Alertmanager (job `alertmanager`), and three rules watch delivery:
  `AlertmanagerNotificationsFailing` (critical) when the Alertmanager gave up on a notification in 15 minutes,
  `AlertmanagerMetricsMissing` (warning) when that scrape fails, and `MonitoringHeartbeat` (info), which fires at all
  times. The Alertmanager example routes the heartbeat alone to a `heartbeat` receiver about every 5 minutes, for a
  dead man's switch on another machine, and a failed delivery to a `delivery` receiver as well as `critical`. Both
  receivers ship with no integration: the check, its URL and the second path are the operator's to supply, and a
  server's own `alertmanager.yml` takes the routes and receivers by hand.
- `deploy.sh server` refuses (exit 5) when a job of the server's `prometheus/scrape.d/` has the name of one in the
  repository's `prometheus.yml`, which Prometheus would refuse on the restart the deploy makes; also on a first install,
  and with `DEPLOY_DROP_JOBS=1`, which now skips only the check of lost jobs of the server's `prometheus.yml` and no
  longer the reading of `scrape.d/`.
