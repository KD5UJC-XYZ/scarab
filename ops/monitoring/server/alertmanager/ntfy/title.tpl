{{- /* SPDX-License-Identifier: Apache-2.0 */ -}}
{{- $n := add (len .alerts) (default 0 .truncatedAlerts) -}}
{{- if eq .status "firing" }}🚨 Alert: {{ else }}{{ if .truncatedAlerts }}🔔 Alerts: {{ else }}✅ Resolved: {{ end }}{{ end -}}
{{ trunc 120 (index .alerts 0).labels.alertname }}{{ if gt $n 1 }} and {{ sub $n 1 }} more{{ end }}
