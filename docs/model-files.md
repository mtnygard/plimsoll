# Writing Plimsoll Model Files

A Plimsoll model file is one EDN map describing either an ordinary queueing
network or a layered system of finite software tasks, entries, nested calls,
and execution resources. Model files contain data only; Plimsoll does not
evaluate Clojure code from them.

If you are new to EDN, the notation used here is small:

- `{...}` is a map of keys to values.
- `[...]` is a vector.
- Names beginning with `:`, such as `:cpu`, are keywords. Keywords are the
  recommended identifiers for models, resources, and classes.
- `;` starts a comment that continues to the end of the line.

## A Minimal Model

This model sends 20 requests per second to one CPU. Each request requires
10 milliseconds (`0.010` seconds) of CPU service:

```clojure
{:plimsoll/schema-version 3
 :model/type :queueing
 :id :minimal-web-service
 :resources [{:id :cpu}]
 :classes [{:id :requests
            :type :open
            :arrival-rate 20.0
            :route [:cpu]
            :demands {:cpu 0.010}}]}
```

Save the map as `model.edn`, start the GUI, and select **Run solve**:

```sh
clojure -M:gui --model model.edn
```

For structured validation and machine-readable results without starting the
GUI:

```sh
clojure -M:solve --model model.edn --format json --view summary
```

Resource and class identifiers must match exactly. For example, the `:cpu`
key under `:demands` refers to the resource whose `:id` is `:cpu`.

## Units

Plimsoll does not impose a particular time unit, but all rates and times in a
model must be consistent. Seconds are usually the easiest choice:

- `:arrival-rate` is arrivals per unit of time, such as requests per second.
- `:service-time`, numeric service demands, and `:think-time` use that same
  unit, such as seconds.
- Throughput is reported per unit of time and response/residence times are
  reported in the chosen time unit.
- `:visits`, `:customers`, `:servers`, utilization, and queue length are
  dimensionless.

If arrival rate is requests per second, express every time in seconds. Mixing
requests per second with service times in milliseconds would inflate load by a
factor of 1,000.

## Top-Level Structure

| Key | Required | Value | Meaning |
| --- | --- | --- | --- |
| `:plimsoll/schema-version` | yes | `3` | Version of the model-file contract. Schema v2 remains readable. |
| `:model/type` | layered models | `:queueing` or `:layered` | Selects the ordinary or layered model shape. Defaults to `:queueing`. |
| `:id` | yes | identifier | Name of the model. Keywords are recommended. |
| `:resources` | yes | vector or list of maps | Service resources in either model shape. At least one is required. |
| `:classes` | queueing | vector or list of maps | Ordinary open and/or closed workload classes. |
| `:tasks` | layered | vector or list of maps | Software concurrency pools, entries, and activities. |
| `:workloads` | layered | vector or list of maps | Open and/or closed entry-point workloads. |
| `:edges` | no | vector or list of maps | Explicit GUI topology. Edges never affect the analytic solve. |
| `:duration` | simulation | positive number | Simulation horizon. |
| `:sample-period` | simulation | positive number | Width of metric buckets. |
| `:warm-up` | no | non-negative number | Unrecorded initialization interval. |
| `:seed` | no | 32 hexadecimal characters | Reproducible native RNG seed. |
| `:start-time` | no | ISO-8601 instant with offset | Wall-clock origin for playback and exports. |
| `:display-time-zone` | no | IANA time-zone name | Civil-time zone used for human-readable labels. |
| `:time-unit` | no | `:milliseconds`, `:seconds`, `:minutes`, or `:hours` | Unit for every numeric simulation time; defaults to `:seconds`. |

The resource order matters only when the GUI infers a drawing. The solver uses
the demands in each workload class and does not route work by resource order or
by `:edges`.

## Layered Tasks and Nested Calls

A `:model/type :layered` model replaces ordinary `:classes` with `:workloads`
and adds `:tasks`. Each task has a finite `:multiplicity` (or `:infinite`), one
or more entries, and sequential activities. A synchronous call retains the
caller task slot until the reply returns; execution resources are released
while waiting. Asynchronous calls continue independently. Forwarding releases
the current task and transfers the original reply continuation.

The analytic `:layered-fixed-point` method is approximate and reports
convergence diagnostics. The discrete-event engine implements the same held
task-slot semantics directly. See [Layered Models](layered-models.md) and the
[fictional multi-tier example](../examples/multitier-travel-search.edn).

## Resources

```clojure
{:id :application :servers 4 :kind :queue}
```

| Key | Required | Default | Value | Meaning |
| --- | --- | --- | --- | --- |
| `:id` | yes | — | unique identifier | Name used by class demand maps and display edges. |
| `:servers` | no | `1` | positive integer | Number of parallel servers at this resource. |
| `:kind` | no | `:queue` | `:queue`, `:delay`, or `:msc` | Resource behavior described below. |

Resource kinds:

- `:queue` is an ordinary queueing service center. It waits when all servers
  are busy.
- `:delay` is an infinite-server or delay center. It contributes service time
  but no queueing delay. Its `:servers` value normally remains `1`.
- `:msc` is the PDQ multiserver/FESC center. It is supported exactly only in a
  model containing one closed class and one resource. Use ordinary `:queue`
  resources with `:servers` greater than one for general multiserver models.

Resource IDs must be unique.

## Workload Classes

Every class has these keys:

| Key | Required | Value | Meaning |
| --- | --- | --- | --- |
| `:id` | yes | unique identifier | Name of the workload class. |
| `:type` | yes | `:open` or `:closed` | Whether work arrives externally or circulates with a fixed population. |
| `:demands` | yes | map | Resource IDs mapped to demand entries. |
| `:route` | yes | vector | Simulation order, containing every demanded resource once. |
| `:entry` | no | resource ID | First displayed station for this workload's source node. It must also appear in `:demands`. |

Class IDs must be unique. A class participates only in resources named by its
`:demands` map. The GUI draws a distinct source node for every workload. When
`:entry` is omitted, it uses the sole root of that workload's explicit display
edges when one exists, otherwise the first participating resource in resource
declaration order. `:entry` affects only the diagram, never the analytic solve.

### Open Classes

An open class has an externally specified arrival rate:

```clojure
{:id :api-requests
 :type :open
 :arrival-rate 35.0
 :route [:gateway :application]
 :demands {:gateway 0.002
           :application {:visits 2.0 :service-time 0.004}}}
```

| Key | Required | Value | Meaning |
| --- | --- | --- | --- |
| `:arrival-rate` | yes | non-negative number | Arrivals per unit of time. The solved class throughput equals this rate. |

An open resource becomes saturated when total offered utilization per server
is at least `1.0`. Plimsoll then reports the model as unstable and its queueing
time and queue length as infinite.

### Closed Classes

A closed class has a fixed circulating population:

```clojure
{:id :interactive-users
 :type :closed
 :customers 50
 :think-time 3.0
 :route [:cpu :database]
 :demands {:cpu 0.020
           :database 0.050}}
```

| Key | Required | Default | Value | Meaning |
| --- | --- | --- | --- | --- |
| `:customers` | yes | — | non-negative integer | Fixed number of jobs or users in the class. |
| `:think-time` | no | `0.0` | non-negative number | Average delay between receiving a response and submitting the next request. |

The solver calculates closed-class throughput from population, think time,
service demand, and queueing contention.

### Response-Time SLA

Open and closed classes may declare an optional response-time objective in the
same time unit as service and think times:

```clojure
:response-time-sla 0.100
```

The SLA does not alter the analytic solve. After solving, the GUI compares the
class's end-to-end response time with this value and displays **SLA met** or
**SLA missed**. The value must be positive.

## Parameter Editing in the GUI

The phase-two editor changes numeric parameters without changing model shape.
It supports resource `:servers`; open-class `:arrival-rate`; closed-class
`:customers` and `:think-time`; demand `:visits` and `:service-time`; and the
optional `:response-time-sla` for either class type. IDs, resource kinds,
workload types, topology edges, and demand membership remain read-only.

The same numeric state is available directly in the graph. Click a workload
source to edit its arrival rate or population, think time, and SLA. Click a
service station to edit server count and expand its per-workload visits and
service times. Inline changes stay synchronized with the full parameter drawer
and use the same changed-since-solve indicator, validation, Reset, and solve
workflow.

For layered models the GUI displays both execution resources and software task
pools, plus host and call edges. Resource capacity and workload population/rate
remain editable; task multiplicity and activity structure remain file-authored.

Edits remain in the browser until **Run updated solve** is selected. During
that interval, existing metrics are retained but explicitly marked as results
from the previous solve. The Reset action restores the last solved parameter
snapshot.

## Demand Entries

Each key in `:demands` must name a resource. Its value can use either of two
equivalent forms.

A number specifies total service demand per completed class transaction:

```clojure
:demands {:cpu 0.008}
```

A map separates visit count from service time per visit:

```clojure
:demands {:cpu {:visits 2.0
                :service-time 0.004}}
```

Both examples have service demand `2 × 0.004 = 0.008` time units per
transaction.

| Demand-map key | Required | Default | Value | Meaning |
| --- | --- | --- | --- | --- |
| `:service-time` | yes | — | non-negative number | Average service time for one visit. |
| `:visits` | no | `1.0` | non-negative number | Average visits per completed class transaction. Fractional values are allowed. |

The numeric form is convenient when total demand is known. Use the map form
when visit rate matters, particularly for open multiserver nodes and fan-out.
Omit a resource from a class's demand map when that class does no work there.

## Time-Varying Simulation Inputs

Simulation uses the scalar analytic fields as defaults and reads optional
overrides from `:simulation` maps. Every class's `:route` defines the order in
which a transaction reaches its demanded resources.

```clojure
{:plimsoll/schema-version 3
 :model/type :queueing
 :id :daily-spike
 :duration 300.0
 :sample-period 1.0
 :warm-up 30.0
 :start-time "2026-07-20T13:00:00Z"
 :display-time-zone "America/Chicago"
 :time-unit :seconds
 :resources
 [{:id :application
   :servers 4
   :simulation
   {:servers {:curve :keyframes
              :interpolation :step
              :points [[0 4] [180 2] [240 4]]}}}]
 :classes
 [{:id :requests
   :type :open
   :arrival-rate 20.0
   :route [:application]
   :simulation
   {:interarrival
    {:distribution :exponential
     :rate {:curve :keyframes
            :points [[0 20] [60 20] [90 80] [180 25]]}}}
   :demands
   {:application
    {:visits 1.0
     :service-time 0.010
     :simulation
     {:service-time {:distribution :lognormal
                     :mean 0.010
                     :stddev 0.004}}}}}]}
```

Curve values may be finite numbers, keyframes with `:linear` or `:step`
interpolation, sine or pulse forms, or `:compose` forms using `:add`,
`:subtract`, `:multiply`, `:divide`, `:min`, `:max`, or `:clamp`. Server and
closed-customer curves must be stepwise and integral.

Supported distributions are `:deterministic` (`:value`), `:exponential`
(`:rate` or `:mean`), `:uniform` (`:min` and `:max`), and `:normal` or
`:lognormal` (`:mean` and `:stddev`). Distribution parameters may themselves
be curves.

At a route step, fractional visits are treated as expected visits: the
simulator performs the integral number of visits and samples one additional
visit using the fractional remainder. Open workloads leave after their route;
closed workloads sample think time and begin the route again.

Run from the CLI with `clojure -M:simulate`. JSON and EDN are written to
stdout by default; CSV and PNG require `--output`. If no seed is supplied, the
simulator generates and records a 32-character hexadecimal seed for replay.
Timeline fields can be overridden with `--start-time`,
`--display-time-zone`, and `--time-unit`.
Seeds initialize Apache Commons RNG 1.7's `XO_RO_SHI_RO_128_PP` provider;
Plimsoll does not implement its own pseudorandom generator. Results record the
provider, library version, and simulation-engine version. Exact replay is
guaranteed for identical model and run inputs under that recorded engine
version.

Simulation time remains relative internally. When `:start-time` is present,
exports derive each bucket's absolute start and end by adding its relative time
to that instant using `:time-unit`. `:display-time-zone` changes presentation
labels but not event ordering. Warm-up remains outside the displayed timeline.

The browser dashboard includes a play/pause scrubber. Selecting a bucket moves
the shared chart crosshair and projects that bucket's interval-average resource
and workload metrics onto the topology. Instantaneous state and animated route
transitions are intentionally deferred; see [the backlog](backlog.md).

## Display Edges

By default, the GUI connects each class's participating resources in resource
order. A closed class also receives an edge from its last resource back to its
first. Add top-level `:edges` when that inferred picture does not represent the
system you want to show:

```clojure
:edges [{:id :gateway-to-app
         :source :gateway
         :target :application
         :class-id :api-requests
         :label "HTTP call"
         :closed false}]
```

| Key | Required | Default | Meaning |
| --- | --- | --- | --- |
| `:source` | yes | — | ID of the source resource. |
| `:target` | yes | — | ID of the target resource. |
| `:id` | no | generated from position | Stable display identifier for the edge. |
| `:class-id` | no | none | Workload class associated with the edge. `:class` is accepted as an alias. |
| `:label` | no | none | Text displayed with the edge. |
| `:closed` | no | `false` | Whether the GUI should present the edge as a closed-loop connection. |

When a non-empty `:edges` collection is present, it replaces all inferred
edges. Edge endpoints must name resources. Class metadata on an edge is for
display only and does not add demand, route traffic, or change results.

## How the Solver Is Selected

There is no solver-method setting in a model file. `solve` chooses a method
from the class types and resource configuration.

| Model shape | Reported `:method` | Exactness and behavior |
| --- | --- | --- |
| Open classes only | `:open-queueing-network` | Single-server queues use M/M/1 behavior; multiserver queues use Erlang C with the visit-weighted average service time; delay centers do not queue. |
| Closed classes, only single-server queues and delay centers | `:closed-multiclass-mva` | Exact product-form Mean Value Analysis (MVA), for one or multiple classes. |
| Closed classes with an ordinary `:queue` having more than one server | `:closed-multiclass-mva-approx` | Multiserver MVA approximation. Result includes `:approximate? true`. |
| Exactly one closed class and one `:msc` resource | `:closed-single-msc-fesc` | Exact PDQ MSC/FESC calculation. Result includes `:approximate? false`. |
| Both open and closed classes | `:mixed-open-closed-mva-approx` | Open queues are solved first; their queue lengths become background contention for closed-class MVA. Result includes `:approximate? true`. |

A closed model that uses `:msc` outside the exact one-class, one-resource shape
is rejected. Use `:kind :queue` with `:servers` greater than one when the
closed multiserver approximation is appropriate.

The open solver assumes stationary arrival and service behavior consistent
with M/M/1 or Erlang-C queueing models. Model classes that share a multiserver
resource with very different service-time distributions cautiously because
that node uses a pooled average service time.

## Understanding Results

`solve` returns a Clojure map. The GUI displays a subset of it, while `report`
prints a compact table.

Top-level result keys:

| Key | Meaning |
| --- | --- |
| `:model` | Model ID. |
| `:method` | Automatically selected solver method from the table above. |
| `:stable?` | Whether the offered workload stays below queue capacity. Closed models are population-bounded. |
| `:approximate?` | Present for closed and mixed solves; indicates an approximate method. |
| `:classes` | Results keyed by class ID. |
| `:nodes` | Results keyed by resource ID. |

Important class metrics:

- `:throughput` is completed class transactions per unit of time.
- `:response-time` is total residence time across participating resources.
- `:queue-length` is the class's total average population at resources.

Important resource metrics:

- `:residence-time` includes service and queueing time.
- `:queue-length` is the average number in service and waiting.
- `:utilization` is total busy-server demand. At a multiserver resource, `2.5`
  means an average of 2.5 servers are busy; it is not 250% per server.
- `:utilization-per-server` divides total utilization by `:servers`. Values at
  or above `1.0` indicate saturation for an open queue.
- `:classes` contains the per-class contribution at that resource.

The text report abbreviates throughput, response time, and queue length as
`X`, `R`, and `Q`.

## Modeling Limits to Keep in Mind

- `:edges` are a diagram, not a routing network. Demand and visits determine
  analytic load.
- Residence times from all participating resources are added. If calls happen
  in parallel, the reported end-to-end response time is therefore a
  conservative sum rather than the maximum branch latency.
- General closed multiserver and all mixed open/closed results are
  approximations.
- The current solver models load-independent service demands. It does not
  model finite buffers, priorities, blocking, or state-dependent routing.

## Complete Examples

| Example | What it demonstrates | Solver method |
| --- | --- | --- |
| [`checkout-platform.edn`](../examples/checkout-platform.edn) | Basic open network, multiserver queue, delay center, both demand forms | `:open-queueing-network` |
| [`product-page-cache-fanout.edn`](../examples/product-page-cache-fanout.edn) | Multiple open classes, visit counts, explicit display topology | `:open-queueing-network` |
| [`flash-sale-overload.edn`](../examples/flash-sale-overload.edn) | Saturation and unstable open results | `:open-queueing-network` |
| [`warehouse-handhelds.edn`](../examples/warehouse-handhelds.edn) | Order pickers and inventory auditors sharing warehouse systems | `:closed-multiclass-mva` |
| [`machine-repair-shop.edn`](../examples/machine-repair-shop.edn) | Factory machines circulating through a repair shop | `:closed-multiclass-mva-approx` |
| [`load-test-thread-pool.edn`](../examples/load-test-thread-pool.edn) | Virtual users exercising an application thread pool | `:closed-single-msc-fesc` |
| [`hospital-records-system.edn`](../examples/hospital-records-system.edn) | Automated messages and clinicians sharing patient-record systems | `:mixed-open-closed-mva-approx` |
