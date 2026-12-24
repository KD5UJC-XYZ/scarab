#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Prints one receiver's Alertmanager webhook for an ntfy topic, with the compact templates of ntfy/ inline
(alertmanager.example.yml says why):

    ntfy_webhook.py <topic URL> <priority>

The output is an entry of the receiver's `webhook_configs`, to indent under it:

    - url: '<topic URL>?priority=<priority>&template=yes&t=<ntfy/title.tpl>&m=<ntfy/message.tpl>'
      max_alerts: 10
      send_resolved: true

The templates are percent-encoded, without their licence line. A query parameter the topic URL already has (an
access token's `auth`) is kept, unless it is one of those set here under any of ntfy's names for it, which ntfy reads
in a query as in a header. MAX_ALERTS is the cap the templates' size bound counts on
(scripts/tests/test_monitoring_alerts.py).
"""
import argparse
import pathlib
import re
import urllib.parse

HERE = pathlib.Path(__file__).resolve().parent
MAX_ALERTS = 10
PRIORITIES = ("min", "low", "default", "high", "urgent")
# the query parameters set here, under each name ntfy reads them by (server.go, readParam)
SET_HERE = {"x-priority", "priority", "prio", "p", "x-template", "template", "tpl", "x-title", "title", "t",
            "x-message", "message", "m"}
LICENCE = "{{- /* SPDX-License-Identifier: Apache-2.0 */ -}}\n"
TOPIC = re.compile(r"[-_A-Za-z0-9]{1,64}")


def template(name: str) -> str:
    """The template as ntfy receives it."""
    return (HERE / "ntfy" / name).read_text().removeprefix(LICENCE).rstrip("\n")


def webhook_url(topic_url: str, priority: str) -> str:
    parts = urllib.parse.urlsplit(topic_url)
    kept = [(k, v) for k, v in urllib.parse.parse_qsl(parts.query, keep_blank_values=True)
            if k.lower() not in SET_HERE]
    query = kept + [("priority", priority), ("template", "yes"), ("t", template("title.tpl")),
                    ("m", template("message.tpl"))]
    return urllib.parse.urlunsplit((parts.scheme, parts.netloc, parts.path,
                                    urllib.parse.urlencode(query, quote_via=urllib.parse.quote, safe=""), ""))


def webhook(topic_url: str, priority: str) -> str:
    url = webhook_url(topic_url, priority).replace("'", "''")
    return f"- url: '{url}'\n  max_alerts: {MAX_ALERTS}\n  send_resolved: true\n"


def is_topic_url(text: str) -> bool:
    try:
        parts = urllib.parse.urlsplit(text)
        parts.port
    except ValueError:
        return False
    return (parts.scheme in ("http", "https") and bool(parts.hostname) and not parts.fragment
            and not any(c.isspace() for c in parts.netloc)
            and TOPIC.fullmatch(parts.path.rsplit("/", 1)[-1]) is not None)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("topic_url", help="the ntfy topic, http(s)://<ntfy host>[:<port>]/<topic>")
    parser.add_argument("priority", choices=PRIORITIES)
    args = parser.parse_args()
    if not is_topic_url(args.topic_url):
        # the URL is not repeated: it may hold an access token
        parser.error("the topic URL is not http(s)://<ntfy host>[:<port>]/<topic>, a topic of 1 to 64 letters, digits, "
                     "- and _")
    print(webhook(args.topic_url, args.priority), end="")


if __name__ == "__main__":
    main()
