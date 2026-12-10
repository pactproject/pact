# PACT preview HTTP API

Start a separate process with the regular PACT application entrypoint. Mount the
operator-managed config and plugin directory, and set `PACT_PREVIEW_TOKEN` from
a secret store. Use a randomly generated bearer token of at least 32 characters.
The listener binds to `127.0.0.1` and serves one configured backend ID.

```sh
java --enable-preview -cp '/opt/pact/lib/*' io.github.pactproject.app.Main \
  pact-preview-serve /etc/pact/config.yaml /opt/pact/plugins analytics 8080
```

In the PACT container, pass arguments starting with `pact-preview-serve` to the
existing entrypoint. Kubernetes and PostgreSQL are the supported preview
combination. The process uses the configured Kubernetes source and PostgreSQL
backend credentials. No controller, reconciler or policy apply operation starts
in this mode. Read operations use the same live source and planner as the CLI.

## Agent access

Use an authenticated TLS reverse proxy with access to the listener's loopback
address, such as a proxy sidecar in the same pod, or use an approved port-forward
with a local client. Grant access only to trusted infrastructure roles. A bearer
token holder can inspect the selected backend's catalog and policy metadata,
including resource, principal, grant and owner names, and propose alternative
declarations within that configured instance. Keep the token in the
`Authorization` header and exclude it from URLs and access logs. Avoid recording
request and response bodies in proxy logs. Configure request and upstream timeouts,
connection limits, and rate limits on the proxy. The service handles requests
serially and loads configuration and plugins at each observation.

Use a preview-specific Kubernetes service account with the reads this workflow
requires, including DataAccess list permission in the configured source scope
and named Secret reads where policies use password references. Existing Secret
lookup and cross-namespace opt-in rules apply to both current and proposed
declarations. The report excludes Secret contents but can expose reference
metadata. Protect the preview process and its files with the same care as
the controller because PostgreSQL preview uses the backend's configured database
credential. [Kubernetes state provider](../pact-kubernetes/README.md)

## Request

`POST /v1/preview` accepts `Content-Type: application/json` and
`Authorization: Bearer <token>`. The JSON object supports two optional arrays.
`upserts` contains inline DataAccess objects with `apiVersion`, `kind`,
`metadata.namespace`, `metadata.name` and `spec`. `deletes` contains
`namespace/name` strings. Each key may occur once across both arrays. An
empty object previews the current declarations. The limit is 1 MiB and 100
combined edits. Configuration, plugin paths and backend ID are fixed by the
operator at startup. The server stages the submitted manifests in temporary
files for the existing plugin interface and removes them after the observation.

```json
{
  "upserts": [
    {
      "apiVersion": "pactproject.github.io/v1",
      "kind": "DataAccess",
      "metadata": {"namespace": "team-a", "name": "reporting"},
      "spec": {
        "resources": [
          {
            "analytics": {"database": "appdb"},
            "access": [{"users": ["analyst"], "permissions": {"database": ["CONNECT"]}}]
          }
        ]
      }
    }
  ],
  "deletes": ["team-a/old-policy"]
}
```

## Response

HTTP 200 returns the CLI report. For HTTP requests, `source.upserts` lists
DataAccess keys. `actual` and `desired` use the backend's report structure.
The sample shows a complete observation of an already-converged, empty policy.

```json
{
  "backendId": "analytics",
  "source": {"provider": "kubernetes", "currentResources": [], "upserts": [], "deletes": []},
  "observationStartedAt": "2026-12-10T09:00:00Z",
  "observedAt": "2026-12-10T09:00:01Z",
  "actual": {"currentDatabases": [], "databases": {}, "roleLoginAttributes": {}},
  "desired": {"proposedDatabases": [], "enteredDatabases": [], "releasedDatabases": [], "databases": {}, "identities": []},
  "sql": [],
  "complete": true,
  "incompleteReasons": []
}
```

`sql` is an ordered array of objects with `database` and `statement`.
Check `complete` before using it. An incomplete report has HTTP 200,
`complete: false`, reasons describing the missing effects, and an empty
`sql` array. The observation can become stale as either source changes.
[PostgreSQL preview limitations](../pact-postgresql/README.md#testing)

Errors return JSON such as `{"error":"invalid_request"}`.

| HTTP status | Error | Meaning |
|---|---|---|
| 400 | `invalid_request` | Invalid JSON, request fields or edit structure |
| 401 | `unauthorized` | Missing or invalid bearer token |
| 404 | `not_found` | Unrecognized path or query |
| 405 | `method_not_allowed` | Request method other than POST |
| 413 | `request_too_large` | Request body exceeds 1 MiB |
| 415 | `unsupported_media_type` | Expected uncompressed JSON |
| 422 | `preview_failed` | Provider, backend selection or planning rejected the preview |
| 500 | `internal_error` | Configuration, component initialization, or server error |
