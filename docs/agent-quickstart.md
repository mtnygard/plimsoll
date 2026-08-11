# Plimsoll Agent Quickstart

Use this guide when generating, solving, or evaluating a Plimsoll model. It is
the compact operational contract. For explanations and examples, see
[`model-files.md`](model-files.md).

## Fast Path

1. Write one EDN map to `model.edn`.
2. Validate and solve it:

   ```sh
   clojure -M:solve --model model.edn --format json --view summary
   ```

3. Read `valid`, `stable`, `approximate`, `bottleneck`, `warnings`, and
   `checks` before interpreting class metrics.
4. Revise the model or capacity, then rerun the same command.

For telemetry-derived work, review the study and accept an immutable baseline
before solving. Treat `models/baseline-vNNN.edn` exactly like any other
ordinary queueing model; legacy schema-v2 discovery baselines remain readable,
while new hand-authored models should use schema v3. Provenance, assumptions,
and agent proposals remain beside it
in the study and must not be copied into the model.

For a hard acceptance gate:

```sh
clojure -M:solve --model model.edn --format json --view summary --require-stable --require-exact --max-utilization-per-server 0.85
```

## Minimal Valid Model

```clojure
{:plimsoll/schema-version 3
 :model/type :queueing
 :id :api-service
 :resources [{:id :cpu}]
 :classes [{:id :requests
            :type :open
            :arrival-rate 20.0
            :route [:cpu]
            :demands {:cpu 0.010}}]}
```

With seconds as the time unit, this means 20 requests/second and 10
milliseconds of CPU demand/request. All rates and times must use consistent
units.

## Model Contract

Top level:

| Key | Required | Value |
| --- | --- | --- |
| `:plimsoll/schema-version` | yes | `3` |
| `:model/type` | layered models | `:queueing` (default) or `:layered` |
| `:id` | yes | unique model identifier, preferably a keyword |
| `:resources` | yes | non-empty vector of resource maps |
| `:classes` | yes | non-empty vector of workload maps |
| `:edges` | no | GUI-only topology; never affects solving |
| `:duration` | simulation | positive simulation horizon |
| `:sample-period` | simulation | positive metric bucket width |
| `:warm-up` | no | non-negative unrecorded warm-up |
| `:seed` | no | 32 hexadecimal characters |
| `:start-time` | no | ISO-8601 instant with offset for playback/export labels |
| `:display-time-zone` | no | IANA time zone for civil-time display |
| `:time-unit` | no | `:milliseconds`, `:seconds`, `:minutes`, or `:hours`; default `:seconds` |

Resource:

| Key | Required | Default | Value |
| --- | --- | --- | --- |
| `:id` | yes | — | unique identifier |
| `:servers` | no | `1` | positive integer |
| `:kind` | no | `:queue` | `:queue`, `:delay`, or `:msc` |

Class fields shared by open and closed workloads:

| Key | Required | Value |
| --- | --- | --- |
| `:id` | yes | unique identifier |
| `:type` | yes | `:open` or `:closed` |
| `:demands` | yes | map from resource ID to demand entry |
| `:route` | yes | ordered vector containing every demanded resource once |
| `:entry` | no | GUI-only entry resource; must occur in `:demands` |
| `:response-time-sla` | no | positive target in the model's time unit |

Open class: add non-negative `:arrival-rate`.

Closed class: add integer `:customers` and optional non-negative `:think-time`
(default `0.0`).

Demand entry, either:

```clojure
:cpu 0.008
```

or:

```clojure
:cpu {:visits 2.0 :service-time 0.004}
```

The second form means `demand = visits × service-time`. `:visits` defaults to
`1.0`. Values must be non-negative. Every demand key must name a resource.

## Solver Selection

Do not put a method in the model. Plimsoll selects it.

| Shape | Method | Exact? |
| --- | --- | --- |
| open classes only | `open-queueing-network` | analytic open solver |
| closed; only one-server queues/delays | `closed-multiclass-mva` | yes |
| closed; ordinary queue with `:servers > 1` | `closed-multiclass-mva-approx` | no |
| one closed class + one `:msc` resource | `closed-single-msc-fesc` | yes |
| both open and closed classes | `mixed-open-closed-mva-approx` | no |
| layered tasks, entries, and calls | `layered-fixed-point` | no; reports convergence diagnostics |

Any other use of `:msc` is invalid.

## Output Decision Order

Evaluate a result in this order:

1. `valid`: if false, fix every item in `errors`; do not evaluate metrics.
2. Process exit code: `4` means the solve succeeded but a requested predicate
   failed.
3. `stable`: if false, queueing response and queue length may be unbounded.
4. `approximate`: if true, state that results are estimates.
5. `checks.passed`: if false, inspect `checks.failures`.
6. `warnings`: inspect saturation, high utilization, unused resources, zero
   throughput, SLA misses, and parallel-branch summation.
7. `bottleneck.utilizationPerServer`: highest loaded resource.
8. Class `throughput`, `responseTime`, and `queueLength`.

The runner emits `high-utilization` at `0.8` or above per server and
`saturated-resource` at `1.0` or above. Use
`--max-utilization-per-server` when a different limit must be enforced.

Token-efficient summary output:

```json
{
  "schemaVersion": 3,
  "valid": true,
  "model": "api-service",
  "method": "open-queueing-network",
  "stable": true,
  "approximate": false,
  "bottleneck": {
    "resource": "cpu",
    "utilizationPerServer": 0.2
  },
  "classes": {
    "requests": {
      "throughput": 20.0,
      "responseTime": 0.0125,
      "queueLength": 0.25
    }
  },
  "warnings": [],
  "checks": {"passed": true, "failures": []}
}
```

Use `--view full` to add per-resource and per-class-at-resource metrics.

## Commands

Validate without solving:

```sh
clojure -M:solve --model model.edn --validate --format json
```

Read the model from stdin:

```sh
clojure -M:solve --model - --format json --view summary
```

Emit EDN instead of JSON:

```sh
clojure -M:solve --model model.edn --format edn --view full
```

Generate a starting model:

```sh
clojure -M:solve --template open --format edn
```

Templates: `open`, `closed`, `mixed`, and `msc`.

Evaluation predicates:

```text
--require-stable
--require-exact
--max-utilization-per-server NUMBER
--max-response-time CLASS=NUMBER
--min-throughput CLASS=NUMBER
```

Use a keyword name without the leading colon for `CLASS`, for example
`requests=0.100`. Preserve the namespace for a namespaced ID, such as
`api/requests=0.100` for `:api/requests`.

Exit codes:

| Code | Meaning |
| --- | --- |
| `0` | validation/solve completed and requested predicates passed |
| `2` | model or command input is invalid |
| `3` | solver failed or the model shape is unsupported |
| `4` | solve completed but an evaluation predicate failed |

An unstable solve exits `0` unless `--require-stable` is present.

## Simulation

Run a time-varying discrete-event simulation with the model's run settings or
CLI overrides:

```sh
clojure -M:simulate --model model.edn --duration 300 --sample-period 1 --format json
clojure -M:simulate --model model.edn --format csv --output metrics.csv
clojure -M:simulate --model model.edn --format png --output dashboard.png
clojure -M:simulate --model model.edn --start-time 2026-07-20T13:00:00Z --display-time-zone America/Chicago --time-unit seconds
clojure -M:simulate --model model.edn --replications 24 --threads 4 --confidence 0.95 --relative-error 0.05
```

The result records a 128-bit hexadecimal seed. Pass that seed with `--seed` to
replay the exact run under the same simulation engine version. Random values
come from Apache Commons RNG 1.7's `XO_RO_SHI_RO_128_PP`; the result records
the provider, library version, and engine version.

Optional `:start-time`, `:display-time-zone`, and `:time-unit` fields map
relative buckets to wall-clock labels without changing simulation ordering.
Use `--max-events` and `--max-wall-time-ms` for hard run budgets. Replication
seeds are derived deterministically from the recorded base seed; confidence
stopping is evaluated between parallel waves.

For nested synchronous call trees, queue bridges, and finite handler pools, use
schema-v3 layered tasks and entries. See [`layered-models.md`](layered-models.md).

## Correction Loop

When unstable or over the utilization limit:

1. Find `bottleneck.resource` and saturated/high-utilization warnings.
2. Verify arrival rates, time units, visits, and service times.
3. If inputs are correct, increase that resource's `:servers`, reduce its
   service demand, or reduce offered load.
4. Rerun with the same predicates.

When approximate but exactness is required:

- A closed ordinary multiserver network cannot currently be made exact except
  by changing the model shape.
- The exact `:msc` method permits exactly one closed class and one resource.
- Mixed open/closed solving is always approximate.

## Canonical References

- Machine-readable schema: [`../schemas/plimsoll/model-schema-v3.edn`](../schemas/plimsoll/model-schema-v3.edn)
- Full model guide: [`model-files.md`](model-files.md)
- Domain examples: [`../examples`](../examples)
- Core solver behavior: [`../src/plimsoll/core.clj`](../src/plimsoll/core.clj)
