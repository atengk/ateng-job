{{- define "ateng-job-server.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{- define "ateng-job-server.fullname" -}}
{{- if .Values.fullnameOverride -}}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" -}}
{{- else -}}
{{- $name := default .Chart.Name .Values.nameOverride -}}
{{- if contains $name .Release.Name -}}
{{- .Release.Name | trunc 63 | trimSuffix "-" -}}
{{- else -}}
{{- printf "%s-%s" .Release.Name $name | trunc 63 | trimSuffix "-" -}}
{{- end -}}
{{- end -}}
{{- end -}}

{{- define "ateng-job-server.chart" -}}
{{- printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{- define "ateng-job-server.labels" -}}
helm.sh/chart: {{ include "ateng-job-server.chart" . }}
{{ include "ateng-job-server.selectorLabels" . }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end -}}

{{- define "ateng-job-server.selectorLabels" -}}
app.kubernetes.io/name: {{ include "ateng-job-server.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end -}}

{{- define "ateng-job-server.serviceAccountName" -}}
{{- if .Values.serviceAccount.create -}}
{{- default (include "ateng-job-server.fullname" .) .Values.serviceAccount.name -}}
{{- else -}}
{{- default "default" .Values.serviceAccount.name -}}
{{- end -}}
{{- end -}}

{{- define "ateng-job-server.secretName" -}}
{{- if .Values.secret.existingSecret -}}
{{- .Values.secret.existingSecret -}}
{{- else -}}
{{- include "ateng-job-server.fullname" . -}}
{{- end -}}
{{- end -}}

{{- /* 仅当值为 nil 或空字符串时回退默认值，严格保留布尔 false 与数字 0 */ -}}
{{- define "ateng-job-server.strDefault" -}}
{{- $val := index . 0 -}}
{{- $fallback := index . 1 -}}
{{- if or (kindIs "invalid" $val) (eq (toString $val) "") -}}
{{- $fallback -}}
{{- else -}}
{{- toString $val -}}
{{- end -}}
{{- end -}}
