{{- /* SPDX-License-Identifier: Apache-2.0 */ -}}
Status: {{ .status | title }}{{ if and (ne .status "firing") .truncatedAlerts }}, of the listed alerts{{ end }}
Receiver: {{ trunc 64 .receiver }}
{{- if eq (len .alerts) 1 }}{{ with index .alerts 0 }}

Alert: {{ trunc 120 .labels.alertname }}
{{- with .labels.host }}
Host: {{ trunc 60 . }}{{ end }}
{{- with .labels.container }}
Container: {{ trunc 60 . }}{{ end }}
{{- with .labels.node }}
Node: {{ trunc 60 . }}{{ end }}
{{- with .labels.instance }}
Instance: {{ trunc 60 . }}{{ end }}
{{- with .labels.severity }}
Severity: {{ trunc 20 . }}{{ end }}
Starts at: {{ .startsAt }}
{{- if and .endsAt (ne .endsAt "0001-01-01T00:00:00Z") }}
Ends at: {{ .endsAt }}{{ end }}
{{- with .annotations.summary }}
Summary: {{ trunc 600 . }}{{ end }}
{{- with .annotations.description }}
Description: {{ trunc 1400 . }}{{ end }}
Source: {{ trunc 1200 .generatorURL }}
{{- end }}
{{- else }}
{{ range .alerts }}
{{ if eq .status "firing" }}🔥{{ else }}✅{{ end }} {{ trunc 60 .labels.alertname }}{{ with .labels.severity }} [{{ trunc 12 . }}]{{ end }}
{{- with .labels.host }} {{ trunc 40 . }}{{ end }}{{ with .labels.container }}/{{ trunc 40 . }}{{ end }}
{{- with .labels.node }} {{ trunc 40 . }}{{ end }} since {{ substr 0 16 .startsAt }}Z
{{- with .annotations.summary }}
   {{ trunc 150 . }}{{ end }}
{{- end }}
{{- end }}
{{- with .truncatedAlerts }}

... and {{ . }} more, not listed{{ end }}
