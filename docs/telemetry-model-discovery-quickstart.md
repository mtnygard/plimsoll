# Telemetry model discovery quickstart

Telemetry-assisted discovery turns a bounded trace-and-metric capture into a
reviewable local study. It does not listen for OTLP traffic, run a collector,
or monitor a live system.

## Import an OpenTelemetry capture

Create a study:

```powershell
clojure -M:study init `
  --study studies/checkout `
  --id checkout-baseline `
  --title "Checkout load-test baseline"
```

Prepare two UTF-8 OTLP JSONL files:

- A traces file where every non-blank line is one OTLP `TracesData` object
  containing `resourceSpans`.
- A metrics file where every non-blank line is one OTLP `MetricsData` object
  containing `resourceMetrics`.

Create a mapping profile. Its field contract is
`resources/plimsoll/otel-mapping-schema-v1.edn`; a runnable example is
`test/fixtures/otel/mapping.edn`.

```clojure
{:plimsoll.otel/schema-version 1
 :window {:start "2026-07-25T14:00:00Z"
          :end "2026-07-25T14:15:00Z"}
 :identity {:service "service.name"
            :instance "service.instance.id"}
 :scope {:include-services ["checkout-api" "orders-db"]}
 :workloads {:sampling-factor 1.0}
 :metrics
 {:request-count {:name "http.server.request.count"
                  :class-attribute "http.route"}
  :busy-time {:name "process.cpu.time"
              :class-attribute "workload"
              :resource-attribute "service.name"}
  :capacity {:name "service.instance.count"
             :resource-attribute "service.name"}}
 :redaction {:allow-attributes ["service.name" "service.instance.id"
                                "http.route"]}}
```

Import the bounded files:

```powershell
clojure -M:study import-otel `
  --study studies/checkout `
  --traces telemetry/traces.jsonl `
  --metrics telemetry/metrics.jsonl `
  --mapping telemetry/checkout-mapping.edn
```

Sources are copied unchanged into `imports/` under SHA-256 names. Re-importing
the same source and role reuses the import. Evidence and discovery are new
immutable revisions.

## Review and accept a baseline

```powershell
clojure -M:gui --study studies/checkout
```

Study mode binds only to a loopback address. Review boundaries, resource kinds,
capacity, open workloads, routes, visits, arrival rates, and service times.
Saving creates an assumption revision. Accepting a baseline creates:

- `models/baseline-vNNN.edn`, a standalone schema-v2 model.
- `runs/run-vNNN.edn`, with validity, stability, approximation, checks,
  warnings, bottleneck, full solve results, and supported observed deltas.

An unstable model is retained as a finding. An invalid model is not written.

```powershell
clojure -M:solve `
  --model studies/checkout/models/baseline-v001.edn `
  --format json `
  --view summary
```

## Optional agent proposals

Export a redacted, provider-neutral request:

```powershell
clojure -M:study export-agent-request `
  --study studies/checkout `
  --output agent-request.edn
```

The request contains evidence summaries and gaps, not raw telemetry. An
importable proposal looks like:

```clojure
{:plimsoll.agent/proposal-schema-version 1
 :provider "local-or-approved-provider"
 :model "provider-model-name"
 :proposals
 [{:target {:entity :resource :id "orders-db" :field :kind}
   :value :queue
   :rationale "Requests contend for finite database capacity."
   :limitations "No worker-pool configuration was present."
   :likely-impact "Changes queueing delay at the database."
   :evidence-refs ["evidence-001"]}]}
```

```powershell
clojure -M:study import-agent-proposals `
  --study studies/checkout `
  --input agent-proposals.edn
```

Proposals remain unresolved until an analyst accepts or edits them.

## Dynatrace and Prometheus

For an analyst-guided first extraction, import the
[Dynatrace model-extraction notebook](../examples/dynatrace/model-extraction-notebook.json)
into Latest Dynatrace. It provides first-contact Plimsoll guidance, one
notebook-wide timeframe and segment, DQL sections for topology, workloads,
spans, mixed deployment capacity, and validation, and explicit download
instructions. See
[Dynatrace notebook extraction](dynatrace-notebook-extraction.md) for
compatibility, query-cost, data-handling, and maintenance guidance.

The notebook is for transparent manual discovery and export. Its downloaded
files are not automatically consumed by `import-dynatrace`; use the connector
workflow below when evidence should be normalized directly into a study.

Dynatrace profiles use `:plimsoll.dynatrace/schema-version 1` and query roles
`:resources`, `:topology`, `:workloads`, and `:demands`. Set
`PLIMSOLL_DYNATRACE_URL`, `PLIMSOLL_DYNATRACE_CLIENT_ID`, and
`PLIMSOLL_DYNATRACE_CLIENT_SECRET`; optionally override
`PLIMSOLL_DYNATRACE_SSO_URL`. The adapter uses OAuth client credentials and
current DQL/Smartscape APIs. Tokens and secrets are never persisted.

Prometheus profiles use `:plimsoll.prometheus/schema-version 1` and query roles
`:arrival-rate`, `:capacity`, `:utilization`, and `:service-demand`. Set
`PLIMSOLL_PROMETHEUS_URL` and optionally `PLIMSOLL_PROMETHEUS_TOKEN`. Prometheus
requires an existing discovery topology and never invents routes from metrics.

Both commands require explicit `--from` and `--to` instants. Profiles contain
query text and field/label mappings; raw bounded results are preserved.

## Validation

```powershell
clojure -M:study status --study studies/checkout
clojure -M:study validate --study studies/checkout
```

Commands emit one JSON object on stdout and diagnostics on stderr. Exit `0`
means completion; `2` invalid input/artifacts; `3` I/O, connector,
authentication, or processing failure; and `4` a readiness/revision gate.
