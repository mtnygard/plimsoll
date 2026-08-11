# Layered Models (Schema v3)

Schema v3 adds layered queueing models while retaining the ordinary
`:resources` plus `:classes` shape as `:model/type :queueing`.

Layered models separate two capacities that ordinary queueing networks combine:

- A **task** is a software concurrency pool. A finite task slot remains occupied
  while an entry waits for a synchronous reply.
- A **resource** is execution capacity such as CPU, database service, or broker
  message processing. It is occupied only while an activity performs service.

## Minimal layered model

```clojure
{:plimsoll/schema-version 3
 :model/type :layered
 :id :nested-call
 :duration 60.0
 :sample-period 1.0
 :resources [{:id :web-cpu :servers 4}
             {:id :database :servers 8}]
 :tasks
 [{:id :web
   :multiplicity 20
   :host :web-cpu
   :entries
   [{:id :web/handle
     :activities
     [{:id :accept :service-time 0.001}
      {:id :query
       :call {:type :synchronous :destination :database/query}}
      {:id :respond :service-time 0.001}]}]}
  {:id :database-task
   :multiplicity 8
   :host :database
   :entries
   [{:id :database/query
     :activities [{:id :execute :service-time 0.010}]}]}]
 :workloads
 [{:id :bff-calls
   :type :closed
   :customers 40
   :think-time 0.0
   :entry :web/handle}]}
```

Entries execute activities in declaration order. An activity may perform local
service, make one call, or do both in that order. Local service uses the
activity's `:resource` when present and otherwise its task's `:host`.

Call types:

- `:synchronous`: retain the caller task slot and resume after the callee replies.
- `:asynchronous`: enqueue the callee independently and continue immediately.
- `:forwarding`: release the current task slot and transfer the original reply
  continuation to the destination. A forwarding call must be the entry's last
  activity.

Schema v3 initially supports sequential activity lists. Fork/join, priorities,
finite buffers, arbitrary locks, and cyclic blocking call graphs are outside the
initial contract.

## Solving and Simulation

The headless analytic command selects `:layered-fixed-point` automatically:

```sh
clojure -M:solve --model examples/multitier-travel-search.edn --format json --view full
```

This is a damped decomposition approximation. It iterates entry traffic,
execution-resource queues, task holding times, nested reply times, and closed
workload throughput. Results include `convergence.converged`, `iterations`, and
`maxRelativeError`; do not use an unconverged estimate as a capacity answer.
The solver reserves headroom at closed-network capacity frontiers so a finite
population settles instead of oscillating between zero load and overload.

The discrete-event engine is the higher-fidelity path for a final estimate:

```sh
clojure -M:simulate --model examples/multitier-travel-search.edn \
  --replications 24 --threads 4 --confidence 0.95 --relative-error 0.05 \
  --max-wall-time-ms 30000 --format json
```

Replications use deterministic seeds derived from the recorded base seed and
are aggregated in replication-index order. Precision stopping is checked only
between parallel waves. `--max-events` limits each replication;
`--max-wall-time-ms` limits the experiment. A budget-limited result has
`complete: false`, a `stopReason`, and `simulatedUntil` rather than silently
presenting a partial run as complete.

Simulation summary scopes are:

- `classes`: end-to-end workload throughput, response time, and population;
- `tasks`: software-pool occupancy and utilization, including synchronous wait;
- `nodes`: execution-resource utilization and residence time.

The engine compiles identifiers to integer indexes, uses primitive mutable
state and pooled event/activation objects, and updates metrics only for touched
state. The permanent performance contract and controlled-runner thresholds are
in [`performance-guardrails.md`](performance-guardrails.md).

## Fictional Multi-tier Example

[`multitier-travel-search.edn`](../examples/multitier-travel-search.edn) is an
entirely fictional system with synthetic values. A fixed population of mobile
sessions enters an edge-handler pool, which remains occupied while a search
service synchronously visits profile, catalog, pricing, cache, and data tiers.
The search service also emits an independent asynchronous audit activity. This
demonstrates nested resource holding without encoding a real system topology.

## Compatibility

Schema-v2 models remain readable. A schema-v3 ordinary queueing model uses the
same resources, classes, demands, and routes, with `:model/type :queueing`
optional. Published examples use schema v3.
