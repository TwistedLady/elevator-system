{{- define "elevator.authSecretName" -}}
{{- .Values.api.auth.existingSecret | default "elevator-api-auth" -}}
{{- end -}}

{{- define "elevator.authSecretData" -}}
{{- if not (hasKey .Values.api "generatedAuth") -}}
{{- $live := lookup "v1" "Secret" .Release.Namespace "elevator-api-auth" | default dict -}}
{{- $data := get $live "data" | default dict -}}
{{- $client := get $data "client-secret" -}}
{{- if .Values.api.auth.clientSecret -}}
{{- $client = .Values.api.auth.clientSecret | b64enc -}}
{{- else if or (not $client) (eq $client ("dev-secret" | b64enc)) -}}
{{- $client = randAlphaNum 40 | b64enc -}}
{{- end -}}
{{- $key := get $data "jwt-signing-key.pem" -}}
{{- if not $key -}}
{{- $key = genPrivateKey "rsa" | b64enc -}}
{{- end -}}
{{- $_ := set .Values.api "generatedAuth" (dict "client-secret" $client "jwt-signing-key.pem" $key) -}}
{{- end -}}
{{- toYaml .Values.api.generatedAuth -}}
{{- end -}}
