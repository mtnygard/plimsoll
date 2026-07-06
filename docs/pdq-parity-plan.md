# PDQ Parity Plan

Goal: implement a Clojure equivalent of Neil Gunther's PDQ model coverage,
using Clojure data structures as the primary API.

## Full Parity Target

The parity target is model-family compatibility, not line-for-line API cloning.
The Clojure API should be idiomatic, but it should represent and solve the same
kinds of queueing-network models PDQ users expect.

## Model Families

- Open queueing networks.
- Closed queueing networks.
- Mixed open/closed queueing networks.
- Single-class and multiclass workloads.
- Single-server queueing centers.
- Multi-server queueing centers.
- Delay centers.
- Load-independent service demands.
- Visit-ratio plus service-time demand specification.
- Saturation/stability reporting.
- Per-class and per-node throughput, response time, queue length, and
  utilization.
- PDQ-flavored construction and result-access helpers.

## Solver Coverage

- Open product-form models: implemented.
- Closed exact MVA for single-server and delay centers: implemented.
- Closed multiclass MVA for single-server and delay centers: implemented.
- Closed single-class/single-node MSC/FESC: implemented.
- General closed multi-server MVA: implemented as approximation.
- Mixed open/closed models: implemented as approximation.
- Bounds/asymptotic helpers: partially implemented.
- PDQ report compatibility: partial.
- Numerical validation against PDQ example catalog: partially implemented.

## Execution Plan

1. Keep the data-first API stable.
2. Add PDQ-flavored aliases where they make migration easier.
3. Implement exact closed multiclass MVA.
4. Add mixed-network support with explicit approximation metadata if exact
   product-form mixed solving is not available yet. Done for approximate mixed
   MVA.
5. Add bounds helpers for quick sanity checks.
6. Build a PDQ example-validation suite from the public PDQ examples.
   Done for every public R demo family in the PDQ 7.0.0 source distribution:
   `DBcluster`, `allen`, `bookstore`, `cloud`, `diskoptim`, `ebiz`, `httpd`,
   `mm1`, `mm1n`, `mmm`, `moreq`, `morez`, `multiwo`, `passport`, `spamcan`,
   and `vmware`.
7. Expand reports until they expose the same major result categories as PDQ.

## Current Non-Parity Items

These are not acceptable as final parity gaps, but they are currently tracked:

- Mixed open/closed exact solving.
- Full global-state PDQ C/R API compatibility. The Clojure API intentionally
  remains immutable and data-first, with PDQ-flavored pure helpers for
  migration.
- Exhaustive point-by-point acceptance for plotting sweeps. Each sweep demo is
  covered by representative points; more can be added when needed.
