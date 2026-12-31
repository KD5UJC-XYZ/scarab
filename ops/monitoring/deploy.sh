#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Deploys the monitoring server or a worker's agent over ssh (see README.md).
#
#   deploy.sh leios-dashboard <ssh destination> <remote server dir>
#   deploy.sh server <ssh destination> <remote dir> <bind address>
#   deploy.sh agent  <ssh destination> <remote dir> <host name> <server address>
#
# For an agent, UNIX_DISABLED_COLLECTORS (if set) is passed on: on Docker Desktop hosts use
# UNIX_DISABLED_COLLECTORS=arp,netdev,netstat,softnet.
# Extra ssh options (a key, a port) go in $SSH_OPTS, e.g. SSH_OPTS="-p 2222".
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
ssh_() { ssh $SSH_OPTS -o BatchMode=yes "$@"; }
SSH_OPTS=${SSH_OPTS:-}

copy() { # <part> <dest> <dir>: the part's tracked files (git ls-files), so that no untracked local file, such as an
  # operator's own rule kept beside the checkout, reaches the server. .env, data, the receivers and the operator's scrape
  # jobs are not tracked, and excluded again here. tar replaces a file of the same name and deletes none (README.md,
  # "The operator's own files").
  git -C "$here/$1" ls-files -z -- . \
    | tar -C "$here/$1" --exclude=.env --exclude=data --exclude=.docker --exclude=alertmanager/alertmanager.yml \
        --exclude=prometheus/scrape.d -czf - --null -T - \
    | ssh_ "$2" "mkdir -p '$3' && tar -C '$3' -xzf -"
}
valid() { # <what> <value> <extended regular expression>: the arguments reach the remote shell, which runs as root on the
  # server, so each must be one plain word there (no space, quote or shell metacharacter, no leading dash)
  [[ $2 =~ $3 ]] || { echo "deploy.sh: the $1 '$2' must match $3" >&2; exit 2; }
}
dir_form='^[A-Za-z0-9._/][A-Za-z0-9._/-]*$'
dest_form='^[A-Za-z0-9_][A-Za-z0-9_.@:-]*$'

keeps_hand_added_jobs() { # <dest> <dir>: refuse to replace a live prometheus.yml whose own scrape jobs would be lost
  # (DEPLOY_DROP_JOBS=1 drops them), and to start Prometheus with a job of scrape.d/ under a name prometheus.yml uses
  local live status=0 drop=()
  [ "${DEPLOY_DROP_JOBS:-}" = 1 ] && drop=(--drop-jobs)
  live=$(mktemp -d)
  # the server's prometheus.yml and scrape.d/*.yml, only read there. No directory or neither file (a fresh install)
  # is fine; any other failure to read them stops the deploy before it copies anything.
  ssh_ "$1" "set -e; [ -e '$2' ] || exit 0; cd '$2'
    if [ -e prometheus ] && ! { [ -r prometheus ] && [ -x prometheus ]; }; then echo 'prometheus/ unreadable' >&2; exit 5; fi
    [ -e prometheus ] || exit 0
    cd prometheus; set --
    if [ -e prometheus.yml ]; then set -- prometheus.yml; fi
    for f in scrape.d/*.yml; do if [ -e \"\$f\" ]; then set -- \"\$@\" \"\$f\"; fi; done
    [ \$# -eq 0 ] || tar -cf - -- \"\$@\"" </dev/null > "$live/read.tar" || status=$?
  mkdir "$live/server"
  if [ "$status" -eq 0 ] && [ -s "$live/read.tar" ]; then tar -C "$live/server" -xf "$live/read.tar" || status=$?; fi
  if [ "$status" -ne 0 ]; then
    rm -rf "$live"
    echo "deploy.sh: could not read the server's prometheus.yml or prometheus/scrape.d/; stopping before any copy" >&2
    exit 4
  fi
  python3 -I "$here/scrape_jobs.py" "${drop[@]}" "$here" "$live/server" || status=$?
  rm -rf "$live"
  [ "$status" -eq 0 ] || exit "$status"
}

git -C "$here" rev-parse --is-inside-work-tree >/dev/null 2>&1 \
  || { echo "deploy.sh ships the checkout's tracked files: run it from a git checkout" >&2; exit 2; }
if [ -n "$(git -C "$here" ls-files --deleted -- .)" ]; then
  echo "deploy.sh: tracked files are deleted in the checkout; restore them or commit the deletion first" >&2; exit 2
fi

case "${1:-}" in
  leios-dashboard)
    [ $# -eq 3 ] || { echo "usage: $0 leios-dashboard <dest> <server dir>" >&2; exit 2; }
    dest=$2 dir=$3
    valid "ssh destination" "$dest" "$dest_form"; valid "remote directory" "$dir" "$dir_form"
    model=$(mktemp)
    trap 'rm -f "$model"' EXIT
    python3 "$here/leios/build_dashboard.py" --output "$model"
    # The completed local model reaches Grafana in one rename, also on a redeploy.
    ssh_ "$dest" "set -e; cd '$dir/grafana/dashboards'; tmp=\$(mktemp .leios.XXXXXXXX);
      trap 'rm -f \"\$tmp\"' EXIT; cat > \"\$tmp\"; chmod 0644 \"\$tmp\"; mv -f \"\$tmp\" scarab-leios.json" < "$model"
    ;;
  server)
    [ $# -eq 4 ] || { echo "usage: $0 server <dest> <dir> <bind address>" >&2; exit 2; }
    dest=$2 dir=$3 bind=$4
    valid "ssh destination" "$dest" "$dest_form"; valid "remote directory" "$dir" "$dir_form"
    valid "bind address" "$bind" '^[0-9A-Fa-f.:]+$'
    keeps_hand_added_jobs "$dest" "$dir"
    copy server "$dest" "$dir"
    ssh_ "$dest" bash -s -- "$dir" "$bind" <<'REMOTE'
set -euo pipefail
dir=$1 bind=$2
cd "$dir"
if [ ! -f .env ]; then
  pass=$(head -c 24 /dev/urandom | base64 | tr -d '/+=' | head -c 24)
  printf 'BIND_ADDR=%s\nDATA_DIR=%s/data\nGRAFANA_ADMIN_USER=admin\nGRAFANA_ADMIN_PASSWORD=%s\nPROMETHEUS_RETENTION=180d\n' \
    "$bind" "$dir" "$pass" > .env
  chmod 600 .env
  echo "wrote $dir/.env (Grafana admin password inside)"
fi
mkdir -p data/prometheus data/alertmanager data/loki data/grafana grafana/dashboards/imported
# the operator's scrape jobs (prometheus.yml's scrape_config_files): created empty, never written
mkdir -p prometheus/scrape.d
chown -R 65534:65534 data/prometheus data/alertmanager; chown -R 10001:10001 data/loki; chown -R 472:0 data/grafana
# the receivers are the operator's: start from the example (which sends nothing), never overwrite
if [ ! -f alertmanager/alertmanager.yml ]; then
  cp alertmanager/alertmanager.example.yml alertmanager/alertmanager.yml
  echo "wrote $dir/alertmanager/alertmanager.yml from the example (no receivers): add yours"
fi
# community dashboards, fetched rather than committed: Node Exporter Full (grafana.com 1860)
if [ ! -s grafana/dashboards/imported/node-exporter-full.json ]; then
  curl -fsSL https://grafana.com/api/dashboards/1860/revisions/latest/download \
    | sed 's/\${DS_PROMETHEUS}/prometheus/g' > grafana/dashboards/imported/node-exporter-full.json \
    || echo "could not fetch the Node Exporter Full dashboard; skipped"
fi
docker compose up -d --remove-orphans
# compose recreates a container only when its definition changed, so Prometheus is told of new files here. Its rules
# and scrape.d/ are directories and take a reload; prometheus.yml is mounted as one file, which tar replaced (a new
# inode), so the container still reads the old one until it restarts. The reload's SIGHUP is sent from inside the
# container: `docker kill --signal` cancels the restart policy for the container's next exit, so a Prometheus that
# crashed after it would stay down. An exec reads its stdin, which is the rest of this script: hence </dev/null.
if docker compose exec -T prometheus cat /etc/prometheus/prometheus.yml </dev/null | cmp -s - prometheus/prometheus.yml
then
  docker compose exec -T prometheus kill -HUP 1 </dev/null
else
  docker compose restart prometheus
fi
docker compose ps --format '{{.Name}} {{.Status}}'
REMOTE
    ;;
  agent)
    [ $# -eq 5 ] || { echo "usage: $0 agent <dest> <dir> <host name> <server address>" >&2; exit 2; }
    dest=$2 dir=$3 name=$4 server=$5
    valid "ssh destination" "$dest" "$dest_form"; valid "remote directory" "$dir" "$dir_form"
    valid "host name" "$name" '^[A-Za-z0-9][A-Za-z0-9._-]*$'; valid "server address" "$server" '^[A-Za-z0-9][A-Za-z0-9.:-]*$'
    valid "UNIX_DISABLED_COLLECTORS" "${UNIX_DISABLED_COLLECTORS:-}" '^[A-Za-z0-9_,]*$'
    copy agent "$dest" "$dir"
    ssh_ "$dest" bash -s -- "$dir" "$name" "$server" "${UNIX_DISABLED_COLLECTORS:-}" <<'REMOTE'
set -euo pipefail
dir=$1 name=$2 server=$3 disabled=${4:-}
cd "$dir"
# public images only: an empty client config, so a desktop credential helper that is missing in
# an ssh session (Docker Desktop over ssh) is never asked
mkdir -p .docker && [ -f .docker/config.json ] || echo '{}' > .docker/config.json
export DOCKER_CONFIG=$PWD/.docker
# the rotation driver's textfile directory is the host's own setting: keep it across deploys
textfile=
if [ -f .env ]; then textfile=$(sed -n 's/^TEXTFILE_DIR=//p' .env | tail -n 1); fi
printf 'SCARAB_HOST=%s\nPROMETHEUS_PUSH_URL=http://%s:9090/api/v1/write\nLOKI_PUSH_URL=http://%s:3100/loki/api/v1/push\nUNIX_DISABLED_COLLECTORS=%s\n' \
  "$name" "$server" "$server" "$disabled" > .env
if [ -n "$textfile" ]; then printf 'TEXTFILE_DIR=%s\n' "$textfile" >> .env; fi
docker compose up -d --remove-orphans
docker compose ps --format '{{.Name}} {{.Status}}'
REMOTE
    ;;
  *) sed -n '3,9p' "$0" >&2; exit 2 ;;
esac
