# Simulation Performance Guardrails

Simulation performance is a compatibility contract. A schema or engine change
is incomplete when it preserves numerical behavior but violates the budgets in
this document.

## Controlled-runner floors

- Warmed kernel throughput: at least 500,000 events/second/core.
- Stretch target: 1,000,000 events/second/core.
- Ten million layered events: no more than 20 seconds.
- Representative interactive capacity study: no more than 5 seconds.
- A requested wall-clock budget must be honored within 250 milliseconds.
- Peak retained memory scales with live activations and pending events, not the
  total number of processed events.

Absolute timing floors run only on a pinned controlled runner. Pull requests
also compare candidate and base revisions in the same job; a median regression
greater than 10 percent fails.

## Algorithmic invariants

Timing can be noisy, so the kernel reports work counters. Tests assert that:

- dispatch work is proportional to touched tasks/resources, not all stations;
- metric integration occurs only when the measured state changes or a bucket
  is flushed;
- summary-mode hot-loop work is independent of chart sample frequency;
- processed-event objects are not retained after completion;
- fixed seed, model, replication count, and thread count replay exactly.

Expected counters include event heap pushes/pops, queue operations, task and
resource dispatches, metric state updates, and activation allocation/reuse.

## Enforcement tiers

Pull requests run small deterministic correctness cases, complexity probes,
and candidate-versus-base performance comparisons. The controlled performance
workflow runs on pull requests and pushes to `master` that change engine sources,
performance fixtures, or the benchmark runner, and can also be triggered manually.
It has no scheduled runs. Releases publish the complete benchmark report.

Baselines never update automatically. A baseline change must be reviewed as an
explicit performance-contract change with a rationale.

## Fixture families

- Existing ordinary schema-v3 queueing models.
- Deep synchronous call trees.
- Forwarding chains and correlated replies.
- Multiple finite task pools sharing execution resources.
- High closed populations and open arrival streams.
- Time-varying demand and capacity.
- Summary and full metrics.
- Precision, event, wall-clock, and cancellation stopping paths.
