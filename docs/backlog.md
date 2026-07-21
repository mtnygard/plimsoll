# cljpdq Backlog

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

