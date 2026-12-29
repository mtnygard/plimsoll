# Plimsoll

**Find the safe operating envelope of software systems.**

Plimsoll is a performance-modeling and capacity-analysis workbench. Describe a
system with ordinary data, solve analytic queueing models, simulate changing
demand, derive candidate models from bounded telemetry, and inspect the results
through machine-readable tools or a browser interface.

Its major capabilities are:

1. Analytic queueing-network modeling
2. Time-varying discrete-event simulation
3. Telemetry-assisted model discovery and studies
4. Browser visualization and review
5. Headless, deterministic, agent-friendly execution
6. A Clojure library API

LLM agents should start with the compact
[Agent Quickstart](docs/agent-quickstart.md), then use the headless `:solve`
command for structured validation and results.

![Plimsoll browser workbench showing a solved checkout platform queueing network](docs/images/plimsoll-gui.png)

## Quick Start: Run the Standalone JAR

Install a Java runtime, then download `plimsoll-standalone.jar` from the
[latest GitHub release](https://github.com/mtnygard/plimsoll/releases/latest).
The JAR is self-contained, so you do not need Clojure or a source checkout.

Start with the built-in checkout model or supply an EDN file.

```sh
java -jar plimsoll-standalone.jar
# Or start with your own model
java -jar plimsoll-standalone.jar --model /path/to/model.edn
```

Open <http://127.0.0.1:8080>. The **Model files** menu lets you change models
without restarting Plimsoll.

- **Download starter model** gives you a [commented EDN example](resources/public/starter.edn)
  that you can solve as written or adapt in a text editor.
- **Upload model** validates a local EDN file before replacing the model and
  clearing previous results. The change applies to this running server.
  Plimsoll leaves the original files on disk untouched.
- **Download model** saves the current model, including valid parameter edits
  and simulation settings, even before you solve. The exported EDN includes
  defaults and omits results, original comments, and formatting.

Select **Run solve**. The graph shows service
resources and workload paths; the results show utilization, queue length, and
residence time. Drag to pan, use the mouse wheel or toolbar buttons to zoom,
and choose **Fit** for a whole-network overview. The **Flow** selector switches
between left-to-right and top-to-bottom layouts. With keyboard focus on the
graph, arrow keys pan, `+`/`-` zoom, and `0` fits.

Select **Edit parameters** to tune server counts, workload intensity or
population, think time, visits, service time, and response-time SLA. Model
shape and identifiers stay fixed. You can also click a node in the graph:
workload sources expose their workload parameters, while service stations
expose server count and an expandable list of per-workload demands. When an
input differs from the last solved
snapshot, the GUI marks all displayed results as out of date until the next
solve. SLA results are shown per workload as met or missed.

A minimal model file looks like this:

```clojure
{:plimsoll/schema-version 3
 :model/type :queueing
 :id :minimal-web-service
 :resources [{:id :cpu}]
 :classes [{:id :requests
            :type :open
            :arrival-rate 20.0
            :response-time-sla 0.100
            :route [:cpu]
            :demands {:cpu 0.010}}]}
```

With seconds as the time unit, this describes 20 requests per second and 10
milliseconds of CPU demand per request. Save it as `model.edn` and run:

```sh
java -jar plimsoll-standalone.jar --model model.edn
```

A positional model path and alternate port also work:

```sh
java -jar plimsoll-standalone.jar model.edn --port 9090
```

Run with `--help` for all command-line options. The model path may be anywhere
on the filesystem. EDN is read as data only; no Clojure code is evaluated.

See **[Writing Plimsoll Model Files](docs/model-files.md)** for the complete EDN
structure, every supported key and default, units, demand notation, display
edges, solver selection, result fields, and modeling limitations.

## Telemetry-Assisted Model Discovery

Create a versioned local study from bounded OpenTelemetry traces and metrics,
review measured and derived evidence in the browser, and accept a standalone
schema-v2 baseline:

```sh
clojure -M:study init --study studies/checkout --id checkout-baseline
clojure -M:study import-otel --study studies/checkout \
  --traces telemetry/traces.jsonl \
  --metrics telemetry/metrics.jsonl \
  --mapping telemetry/mapping.edn
clojure -M:gui --study studies/checkout
```

The workflow is import-only: Plimsoll does not expose an OTLP receiver or become
an operational telemetry service. Dynatrace Grail/Smartscape, Prometheus
enrichment, and provider-neutral agent proposals use the same evidence and
study contracts. See the
[telemetry discovery quickstart](docs/telemetry-model-discovery-quickstart.md).
For a transparent, analyst-guided Dynatrace export before connector setup, use
the importable
[Dynatrace model-extraction notebook](tools/dynatrace/model-extraction-notebook.json).

## Choose an Example

Each example is directly runnable after downloading the repository or the
individual model file and replacing the path in the quick-start command.

| Example | Model shape | Solver result |
| --- | --- | --- |
| [`checkout-platform.edn`](examples/checkout-platform.edn) | Open network with queue, multiserver, and delay resources | `:open-queueing-network` |
| [`product-page-cache-fanout.edn`](examples/product-page-cache-fanout.edn) | Open cache hit/miss classes, fan-out visits, explicit GUI edges | `:open-queueing-network` |
| [`flash-sale-overload.edn`](examples/flash-sale-overload.edn) | Saturated open payment tier | Unstable `:open-queueing-network` |
| [`warehouse-handhelds.edn`](examples/warehouse-handhelds.edn) | Order pickers and inventory auditors sharing warehouse systems | Exact `:closed-multiclass-mva` |
| [`machine-repair-shop.edn`](examples/machine-repair-shop.edn) | Factory machines circulating through four repair technicians | `:closed-multiclass-mva-approx` |
| [`load-test-thread-pool.edn`](examples/load-test-thread-pool.edn) | Virtual users exercising a fixed application thread pool | Exact `:closed-single-msc-fesc` |
| [`hospital-records-system.edn`](examples/hospital-records-system.edn) | Incoming lab results and clinicians sharing patient-record systems | `:mixed-open-closed-mva-approx` |
| [`multitier-travel-search.edn`](examples/multitier-travel-search.edn) | Fictional mobile search traffic crossing edge, profile, catalog, pricing, cache, and data tiers | `:layered-fixed-point` |

The method is selected automatically from the model shape. General closed
multiserver and all mixed open/closed results are marked with
`:approximate? true`. The model-file guide explains the assumptions and exact
scope of every method.

## Model Concepts

A model contains:

- **Resources**, such as CPUs, databases, worker pools, or non-queueing delay
  centers. A resource can have one or multiple servers.
- **Open workload classes**, whose arrival rate is specified externally.
- **Closed workload classes**, which have a fixed circulating population and
  optional think time.
- **Demands**, which assign each class either a total service demand or a visit
  count and service time at each participating resource.
- Optional **edges**, which override the GUI drawing but never affect analytic
  load or routing.

Keep time units consistent. If `:arrival-rate` is requests per second, service
demands, service times, and think times must be expressed in seconds.

## Use Plimsoll from Clojure

Require the core namespace, construct a model, and solve it:

```clojure
(require '[plimsoll.core :as p])

(def web-app
  (p/model
   :web-app
   [(p/resource :cpu)
    (p/resource :disk)
    (p/resource :network {:kind :delay})]
   [(p/open-class :requests
                    35.0
                    {:cpu {:visits 2.0 :service-time 0.004}
                     :disk {:visits 0.4 :service-time 0.012}
                     :network 0.002})]))

(def solution (p/solve web-app))
(println (p/report solution))
```

Run the complete source example:

```sh
clojure -M -m web-app
```

### Construct resources and classes

```clojure
;; Resources
(p/resource :cpu)                          ; one queueing server
(p/resource :workers {:servers 8})         ; eight queueing servers
(p/resource :network {:kind :delay})       ; no queueing delay
(p/create-multiserver-closed 300 :threads) ; PDQ MSC/FESC center

;; Open class: id, arrival rate, demands
(p/open-class :web 100.0
                {:cpu 0.003
                 :disk {:visits 0.2 :service-time 0.010}})

;; Closed class: id, customers, think time, demands
(p/closed-class :users 50 3.0
                  {:cpu 0.020
                   :database 0.050})
```

A numeric demand is total service demand. The map form computes demand as
`:visits × :service-time` and also preserves the visit rate needed by the open
multiserver solver.

### Use the PDQ-flavored builder API

All builder operations return new immutable model values:

```clojure
(def model
  (-> (p/init-model :worker-pool)
      (p/add-resource (p/create-multi-node 3 :server))
      (p/add-class (p/create-open :work 2.0 {}))
      (p/set-demand :server :work 1.0)))

(def solution (p/solve model))

(p/get-thruput solution :work)
(p/get-response solution :work)
(p/get-utilization solution :server)
(p/get-residence-time solution :server :work)
(p/get-queue-length solution :server)
```

Aliases include `create-node`, `create-open`, `create-closed`,
`get-throughput`, and `get-response-time`.

### Calculate closed-model bounds

`closed-bounds` returns simple terminal and bottleneck throughput bounds for
every closed class:

```clojure
(p/closed-bounds model)
```

## Understand the Report

`p/report` prints the selected method and stability followed by class and
resource metrics:

- `X` is throughput.
- `R` is response time for a class and residence time for a resource.
- `Q` is average queue length, including work in service.
- `Util` is total busy-server demand. It can exceed `1.0` at a multiserver
  resource.
- `Util/Srv` is utilization divided by the server count. An open queue is
  saturated at `1.0` or higher.

The complete returned-map schema is described in the
[model-file guide](docs/model-files.md#understanding-results).

## Headless and Agent Use

Validate and solve without starting the browser server:

```sh
clojure -M:solve --model model.edn --format json --view summary
```

The command emits deterministic machine-readable JSON or EDN. It supports
stdin, compact and full result views, starter templates, structured validation
errors, sanity warnings, and acceptance predicates such as
`--require-stable`, `--require-exact`, and
`--max-utilization-per-server 0.85`.

See the [Agent Quickstart](docs/agent-quickstart.md) for the concise execution
contract and `schemas/plimsoll/model-schema-v3.edn` for the versioned
machine-readable model schema.

## Simulate Changing Demand

Schema-v3 models can describe time-varying arrival, service, visit, capacity,
population, think-time, and SLA behavior. Run the discrete-event simulator and
replay it with the recorded 128-bit seed:

```sh
clojure -M:simulate --model examples/checkout-platform.edn --duration 300 --sample-period 1
clojure -M:simulate --model examples/checkout-platform.edn --format csv --output metrics.csv
clojure -M:simulate --model examples/checkout-platform.edn --format png --output dashboard.png
```

The browser workbench runs simulations in the background and displays six
synchronized, zoomable metric panels. A play/pause scrubber drives the shared
chart cursor and topology metrics. Select **Show model** to return to the
analytic view while keeping the charts. After editing parameters, run the
updated solve before starting a new simulation. Expand **Seed and clock
settings** to specify a seed, start time, or time zone. Optional `:start-time`,
`:display-time-zone`, and `:time-unit` fields add wall-clock labels while the
engine continues to use relative time. See [Writing Plimsoll Model Files](docs/model-files.md#time-varying-simulation-inputs)
for curve, distribution, route, and run-setting syntax.

Layered models additionally distinguish finite software task pools from their
execution resources and retain task slots across synchronous calls. See
[Layered Models](docs/layered-models.md) for task, entry, activity, forwarding,
and request/reply semantics.

## GUI Topology

Without explicit `:edges`, the GUI connects each class's participating
resources in resource order. Closed workloads also connect their final resource
back to their first.

Each workload also appears as a source node before its first service station.
Open sources show arrival rate; closed sources show population and think time.

![A workload source node preceding its first service station in the GUI topology](docs/images/gui-topology-source-node.png)

Use optional class metadata such as `:entry :api-gateway` when the displayed
entry station cannot be inferred unambiguously. This affects only the drawing.

Use `:edges` to show branches or a different layout. Explicit edges affect only
the drawing; the class demand maps and visit counts remain the solver inputs.
For example, [`product-page-cache-fanout.edn`](examples/product-page-cache-fanout.edn)
draws one cache-miss path branching to four downstream services.

Parallel branches deserve special care: the current solver adds residence
times, so its reported end-to-end response time is a conservative sum rather
than the maximum latency of parallel calls.

Applications can also serve an in-memory model:

```clojure
(require '[plimsoll.gui :as gui])

(def running (gui/start! web-app {:port 8080}))
;; Stop it later with ((:stop running)). Use port 0 for an available port.
```

## Supported Models and Current Limits

Plimsoll currently supports:

- Open single-class and multiclass queueing networks.
- Exact closed single-class and multiclass product-form MVA for single-server
  queues and delay centers.
- Exact PDQ MSC/FESC solving for one closed class at one MSC resource.
- Approximate general closed multiserver models.
- Approximate mixed open/closed models.
- Single-server, multiserver, and delay resources.
- Service-demand and visits-plus-service-time notation.
- Stability reporting and closed-model asymptotic bounds.

It does not currently provide exact mixed or general closed multiserver
solving, finite-buffer queues, priorities, blocking, or state-dependent
routing. See [Writing Plimsoll Model Files](docs/model-files.md#how-the-solver-is-selected)
for the solver assumptions that apply to each supported shape.

---

## Project Development

The remaining sections are for contributors working on Plimsoll itself.

### Run tests

```sh
clojure -M:test
```

### Build the standalone JAR

Install a Java runtime and the
[Clojure CLI](https://clojure.org/guides/install_clojure), then run this from
the repository root:

```sh
clojure -T:build uber
```

The build starts from a clean `target` directory and writes
`target/plimsoll-standalone.jar`. Verify the executable JAR locally with:

```sh
java -jar target/plimsoll-standalone.jar --help
```

### Release the standalone JAR

Every push to `master` on
[the public GitHub repository](https://github.com/mtnygard/plimsoll) runs the
test suite, builds the standalone JAR, smoke-tests it, and creates a GitHub
release for that commit. The release contains
`plimsoll-standalone.jar` and becomes the repository's latest release, so
the download link in the quick start always points to the newest successful
`master` build.

### Run numerical acceptance tests

```sh
clojure -M:acceptance
```

The acceptance fixture covers every public R demo family in the PDQ 7.0.0
source distribution, using representative points for plotting and sweep demos.
See [PDQ Catalog Acceptance Fixtures](docs/acceptance/pdq-catalog-fixtures.md)
for the fixture schema and maintenance workflow.

### PDQ prior art

[Neil Gunther's PDQ distribution](https://www.perfdynamics.com/Tools/PDQcode.html)
is the prior art and numerical reference for Plimsoll's static solves.
