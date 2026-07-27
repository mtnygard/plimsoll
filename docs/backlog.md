# Plimsoll Backlog

## Simulation Playback Fidelity

The first playback release uses existing fixed buckets. Those values are
interval observations, not instantaneous state. The following work is deferred
so a later release can show propagation through the topology more literally.

### Instantaneous boundary snapshots

- Record post-dispatch state at each bucket boundary: waiting and active jobs,
  configured capacity, per-class resource population, closed customers in think
  time, and pending retirements.
- Define the final-duration snapshot as the state immediately before excluded
  final-time events.
- Render snapshots using sample-and-hold; do not interpolate integer state.

### Evaluated input tracks and annotations

- Record the effective arrival/interarrival, service, think, visits, capacity,
  population, and SLA parameters over the displayed timeline.
- Emit annotations for declared curve changes, outages, population changes, and
  other control events so playback can distinguish causes from effects.
- Preserve original parameter paths in each track for GUI inspection.

### Route-transition tracks

- Aggregate workload-source arrivals, transfers between route steps, repeated
  visits, exits, and closed-cycle returns by bucket and class.
- Project these counts onto simulation routes rather than GUI-only display edges.
- Use the aggregates for directional edge animation without retaining raw event
  logs.

## Study Reports

Generate decision-oriented reports from a complete analysis study rather than
from one isolated model or run. A report should remain traceable to the study's
evidence, assumptions, baseline model, variants, scenario factors, resolved
cases, and reproducible run results.

### Report contents

- Summarize the question being studied, the baseline, and the cases compared.
- Show stability transitions, bottleneck changes, utilization, throughput,
  response-time and SLA deltas, warnings, failed checks, and exact versus
  approximate solver methods.
- Distinguish measured, derived, assumed, and missing inputs, including material
  data-quality limitations and assumptions that are highly sensitive.
- Include enough run provenance to reproduce each result: resolved model,
  scenario factors, solver or simulation settings, seed when applicable, and
  engine version.
- Keep supporting evidence and detailed metrics available as appendices without
  exposing raw or sensitive telemetry by default.

### Generation and narrative

- Produce deterministic tables, charts, and factual summaries directly from
  study artifacts.
- Treat reports as versioned study artifacts that can be regenerated when a
  model, scenario, case, or run changes.
- Support a concise analyst report first, with additional presentation formats
  considered later.
- Allow an optional agent to draft conclusions or recommendations, but label
  generated narrative and keep it separate from measured facts and calculated
  results.
