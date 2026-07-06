# cljpdq

`cljpdq` is a small Clojure queueing-network library inspired by Neil
Gunther's PDQ, "Pretty Damn Quick." PDQ currently ships for R and C with
legacy Perl, Python, Java, and PHP implementations, but no Clojure version.

This project uses ordinary Clojure data structures to describe a performance
model, then solves the model to estimate throughput, response time, queue
length, and utilization.

## Current Scope

- Open queueing networks with one or more workload classes.
- Closed, single-class and multiclass interactive models using Mean Value
  Analysis.
- Exact PDQ `MSC`/FESC support for single-class, single-node closed
  multiserver models.
- Mixed open/closed models with explicit approximation metadata.
- Single-server, multi-server, and delay-center resources.
- Simple closed-model asymptotic bounds.
- PDQ-flavored aliases such as `init-model`, `create-node`, `create-open`, and
  `create-closed`.
- Pure PDQ-flavored builder helpers such as `add-resource`, `add-class`,
  `create-multi-node`, `set-demand`, and `set-visits`.
- PDQ-flavored result getters such as `get-thruput`, `get-response`,
  `get-utilization`, `get-residence-time`, and `get-queue-length`.
- Data-first API plus a compact text report.

Closed single-server and delay-center models use product-form MVA. PDQ
`MSC`/FESC models are exact for the PDQ 7 shape of one closed class and one
multiserver node. General closed multiserver and mixed open/closed models are
currently approximate and are marked with `:approximate? true` in solver output.

## Example

```clojure
(require '[cljpdq.core :as pdq])

(def web-app
  (pdq/model
   :web-app
   [(pdq/resource :cpu)
    (pdq/resource :disk)
    (pdq/resource :network {:kind :delay})]
   [(pdq/open-class :requests
                    35.0
                    {:cpu {:visits 2.0 :service-time 0.004}
                     :disk {:visits 0.4 :service-time 0.012}
                     :network 0.002})]))

(println (pdq/report (pdq/solve web-app)))
```

## Model Shape

Resources:

```clojure
(pdq/resource :cpu)
(pdq/resource :workers {:servers 8})
(pdq/resource :network {:kind :delay})
(pdq/create-multiserver-closed 300 :threads)
```

Open workload classes:

```clojure
(pdq/open-class :web 100.0 {:cpu 0.003
                            :disk {:visits 0.2 :service-time 0.010}})
```

Closed workload classes:

```clojure
(pdq/closed-class :users 50 3.0 {:cpu 0.020
                                 :db 0.050})
```

Mixed workload models:

```clojure
(pdq/model
 :mixed
 [(pdq/resource :cpu)]
 [(pdq/open-class :api 20.0 {:cpu 0.004})
  (pdq/closed-class :users 25 2.0 {:cpu 0.010})])
```

Bounds:

```clojure
(pdq/closed-bounds web-app)
```

PDQ-flavored pure builder style:

```clojure
(def m
  (-> (pdq/init-model :mmm)
      (pdq/add-resource (pdq/create-multi-node 3 :server))
      (pdq/add-class (pdq/create-open :work 2.0 {}))
      (pdq/set-demand :server :work 1.0)))

(def s (pdq/solve m))

(pdq/get-thruput s :work)
(pdq/get-response s :work)
(pdq/get-utilization s :server)
```

## Run Tests

```sh
clojure -M:test
```

Run the example:

```sh
clojure -M -m web-app
```

Run the PDQ numerical acceptance harness:

```sh
clojure -M:acceptance
```

The acceptance fixture covers every public R demo family in the PDQ 7.0.0
source distribution, using representative points for plotting/sweep demos.

## References

- Neil Gunther's PDQ distribution page:
  <https://www.perfdynamics.com/Tools/PDQcode.html>
- PDQ is described there as version 7.0.0 with R and C implementations and
  legacy Perl, Python, Java, and PHP implementations.

## PDQ Parity

See [docs/pdq-parity-plan.md](docs/pdq-parity-plan.md) for the full parity
target and the remaining gaps.

See [docs/acceptance/pdq-catalog-fixtures.md](docs/acceptance/pdq-catalog-fixtures.md)
for the fixture format used to compare `cljpdq` against public PDQ example
outputs.
