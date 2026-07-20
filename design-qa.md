# Design QA: topology-aware queue graph

- Source visual truth: `C:\Users\MICHAE~1\AppData\Local\Temp\codex-clipboard-a3f87297-4cc3-4f4c-9ce3-b9ca1a2c637c.png`
- Implementation screenshot: `C:\Users\Michael Nygard\.codex\visualizations\2026\07\19\019f7c08-55b7-7d83-9c57-90b25b6d69db\layout-fanout-after.png`
- Combined comparison: `C:\Users\Michael Nygard\.codex\visualizations\2026\07\19\019f7c08-55b7-7d83-9c57-90b25b6d69db\layout-comparison.png`
- Overload-state screenshot: `C:\Users\Michael Nygard\.codex\visualizations\2026\07\19\019f7c08-55b7-7d83-9c57-90b25b6d69db\layout-overload-after.png`
- Mobile screenshot: `C:\Users\Michael Nygard\.codex\visualizations\2026\07\19\019f7c08-55b7-7d83-9c57-90b25b6d69db\layout-fanout-mobile.png`
- Desktop viewport: 2000 × 1250
- Mobile viewport: 390 × 844
- State: solved cache/fan-out model; solved unstable overload model

## Full-view comparison evidence

The source uses resource declaration order as a wrapping grid. As a result,
fan-out destinations occupy unrelated grid cells and the post-layout edge
renderer produces backward loops and crossings. The revised implementation
derives graph ranks from directed topology: edge cache, web API, then a single
fan-out rank. All five edges move left-to-right, destination cards do not
overlap, and the traffic annotations remain outside cards.

The combined before/after image was inspected at the same solved state. The
source crop and implementation section have different output dimensions, so
the comparison is proportional rather than pixel-identical; the existing
visual language was intentionally preserved.

## Focused-region comparison evidence

The service-flow section screenshots are already focused crops with readable
cards and routes, so no tighter crop was necessary. The fan-out junction,
destination endpoints, edge labels, card spacing, and legend were readable at
full comparison scale.

## Required fidelity surfaces

- Fonts and typography: existing families, hierarchy, weights, and labels are
  preserved. Sub-second residence values now use milliseconds, eliminating the
  scientific-notation wrap seen in narrow cards.
- Spacing and layout rhythm: nodes occupy topology-derived columns with even
  vertical spacing. Six desktop cards have zero overlaps. The 390px layout has
  no horizontal overflow and intentionally becomes a readable vertical list.
- Colors and visual tokens: the existing neutral/green palette is preserved.
  Workload colors are now stable between legend and edges. Saturation uses the
  existing red semantic token.
- Image and icon fidelity: existing service icons are preserved; this change
  introduces no new image assets.
- Copy and content: existing labels remain intact. Explicit edge labels expose
  `20% cache miss`, `1 call`, and `6 calls`; saturation reads `Over capacity`.

## Findings and comparison history

### Iteration 1

- [P1] Resource-order grid contradicts fan-out topology.
  - Fix: replaced wrapping-grid placement with directed rank assignment and
    vertically balanced rank groups.
  - Evidence: revised capture has cache and gateway centered in the first two
    ranks and all four fan-out destinations in the third.
- [P1] Edges loop backward and cross cards.
  - Fix: forward edges now use rank-aware Bézier routing; true back edges use a
    dedicated lower gutter.
  - Evidence: five rendered fan-out edges, no card overlaps, no browser errors.
- [P2] Workload legend colors do not reliably match routes.
  - Fix: class colors now drive both the legend and arrow markers.
- [P2] Saturation is too easy to miss and infinite values look absent.
  - Fix: added a red node treatment, `Over capacity` banner, and infinity glyphs
    for residence time and queue length.

### Iteration 2

- [P2] Edge geometry was sampled while transform transitions were still moving
  cards on first render.
  - Fix: removed transform animation so nodes and SVG routes share one stable
    layout frame.
  - Evidence: overload capture shows four continuous forward edges and the
    payment node correctly isolated in red.
- [P2] Scientific notation plus the seconds suffix wrapped on narrow cards.
  - Fix: sub-second durations now render in milliseconds.
  - Evidence: the final overload and mobile captures have no wrapped metrics.

## Verification

- Desktop fan-out: 6 nodes, 5 routes, 5 edge labels, 0 card overlaps.
- Desktop overload: 5 nodes, 4 routes, `payment` is the only saturated node.
- Mobile: 390px content width equals viewport width; all 6 cards are present;
  SVG edges are hidden for the intentional single-column presentation.
- Primary interaction: Run solve tested for stable and unstable models.
- Browser console: no errors in either desktop model or the mobile model.

No actionable P0, P1, or P2 findings remain. The taller canvas for a rank with
four destinations is an intentional trade-off that avoids crossings and keeps
each service card readable.

## Viewport controls iteration

- Updated source: `C:\Users\Michael Nygard\.codex\visualizations\2026\07\19\019f7c08-55b7-7d83-9c57-90b25b6d69db\layout-fanout-after.png`
- Readable-scale implementation: `C:\Users\Michael Nygard\.codex\visualizations\2026\07\19\019f7c08-55b7-7d83-9c57-90b25b6d69db\viewport-horizontal-readable.png`
- Fit overview: `C:\Users\Michael Nygard\.codex\visualizations\2026\07\19\019f7c08-55b7-7d83-9c57-90b25b6d69db\viewport-horizontal-fit.png`
- Top-to-bottom orientation: `C:\Users\Michael Nygard\.codex\visualizations\2026\07\19\019f7c08-55b7-7d83-9c57-90b25b6d69db\viewport-vertical-fit.png`
- Combined comparison: `C:\Users\Michael Nygard\.codex\visualizations\2026\07\19\019f7c08-55b7-7d83-9c57-90b25b6d69db\viewport-comparison.png`

### Iteration 3

- [P1] The graph's height grows with topology, making complex models dominate
  the page.
  - Fix: moved nodes and edges into a fixed-height spatial viewport with pan
    and zoom transforms.
  - Evidence: the graph remains 620px tall on desktop and 520px on mobile,
    independent of scene dimensions.
- [P1] Users cannot inspect dense regions without losing whole-flow context.
  - Fix: added pointer-centered wheel zoom, Zoom in/out buttons, drag panning,
    keyboard navigation, a live percentage, double-click Fit, and a Fit button.
  - Evidence: the verified transforms changed from 58% fit to 70% zoom, moved
    by exactly the drag delta, and returned exactly to the original fit matrix.
- [P2] The only orientation is left-to-right.
  - Fix: added a Flow selector. Top-to-bottom uses the same ranks with vertical
    edge routing and fits automatically after switching.
- [P2] Cards consume too much space at useful reading scales.
  - Fix: reduced node width, padding, type sizes, metric height, gaps, radii,
    and shadows while preserving the established hierarchy and state colors.
- [P2] Fit is too small to be the default reading state.
  - Fix: the initial view now uses a readable width-fit scale (100% for the
    sample); Fit is an explicit overview action (58% for the sample).

### Viewport verification

- Default: 100% readable scale.
- Fit: 58%, all six nodes and five edges visible.
- Zoom button: 58% to 70% with center anchoring.
- Pan: scene translation followed the tested 80px × 45px pointer movement.
- Refit: restored the exact pre-pan fit transform.
- Top-to-bottom: cache, gateway, and four-target fan-out occupy three distinct
  vertical ranks at 60% fit.
- Mobile: 390px viewport equals 390px content width; 520px graph viewport; all
  controls remain visible.
- Primary interactions and console: solve, orientation, zoom, pan, Fit, and
  mobile resize tested with no browser errors.

The full comparison and focused graph captures were inspected. Typography,
spacing, colors, icons, and copy remain consistent with the existing visual
system; no new image assets were introduced. No actionable P0, P1, or P2
findings remain after this iteration.

## Phase-two parameter editing

- Parameter editor: `C:\Users\Michael Nygard\.codex\visualizations\2026\07\19\019f7c08-55b7-7d83-9c57-90b25b6d69db\phase2-editor.png`
- Changed-since-solve state: `C:\Users\Michael Nygard\.codex\visualizations\2026\07\19\019f7c08-55b7-7d83-9c57-90b25b6d69db\phase2-dirty.png`
- Solved SLA state: `C:\Users\Michael Nygard\.codex\visualizations\2026\07\19\019f7c08-55b7-7d83-9c57-90b25b6d69db\phase2-sla-solved.png`

### Iteration 4

- [P1] Numeric model parameters could not be changed from the browser.
  - Fix: added a focused drawer for server counts, workload intensity or
    population, response-time SLA, visits, and service times. Identifiers,
    workload types, demand membership, and topology remain read-only.
- [P1] Results could be mistaken for current values after an edit.
  - Fix: changed inputs produce an amber solver state, a persistent stale-data
    banner, dashed workload results, `Run updated solve` copy, and an enabled
    Reset action. A successful solve establishes the new clean snapshot.
- [P1] The solver did not explain whether a workload met its response target.
  - Fix: added optional per-workload response-time SLAs and green/red result
    panels with actual and target values. The baseline sample intentionally has
    one met and one missed SLA; the edited 25ms solve has two met SLAs.
- [P2] A parameter surface could permanently reduce graph space.
  - Fix: used an overlay drawer that closes completely off-canvas, preserving
    the graph viewport and its existing pan, zoom, Fit, and orientation tools.
- [P2] The translated closed drawer could contribute to horizontal capture
  bounds.
  - Fix: explicitly clipped document-level horizontal overflow.

### Phase-two verification

- Baseline: 1 SLA met, 1 SLA missed, and no dirty state.
- Dirty edit: stale banner visible; status is `Parameters changed · solve
  required`; both SLA panels report that a solve is awaited.
- Reset: restores the last-solved 15ms SLA and clears dirty state.
- Edited solve: cache-miss arrival rate 120/sec; response 18.601ms against a
  25ms SLA; 2 SLA panels met and 0 missed.
- Closed drawer: left edge 1462px in a 1440px viewport after its transition.
- Mobile: 390px content equals the 390px viewport; drawer width is 390px.
- Browser console and page errors: none.

The full editor, changed state, solved workload region, and mobile dimensions
were inspected. Typography, spacing, semantic colors, and service-card styling
remain consistent with the existing workbench. No actionable P0, P1, or P2
findings remain.

## Workload source nodes

- Hospital mixed-workload view: `C:\Users\Michael Nygard\.codex\visualizations\2026\07\19\019f7c08-55b7-7d83-9c57-90b25b6d69db\workload-sources-hospital.png`
- Cache/fan-out regression view: `C:\Users\Michael Nygard\.codex\visualizations\2026\07\19\019f7c08-55b7-7d83-9c57-90b25b6d69db\workload-sources-fanout.png`

### Iteration 5

- [P1] Workload arrivals were absent from the topology, making the first
  service station appear to create traffic.
  - Fix: added class-colored source nodes and source-to-entry edges. Open nodes
    show arrival rate and response; closed nodes show population and think
    time. Solved SLA state is repeated compactly on the source.
- [P1] Closed loops could place a source in the same rank as its entry station.
  - Fix: inferred topology now marks only the actual return connection as a
    back edge, and rank assignment excludes that edge.
- [P2] Explicit display topology does not always identify a single workload
  root.
  - Fix: added optional class-level `:entry` metadata with validation. It is
    display-only and remains outside the editable parameter surface.

### Workload-source verification

- Hospital: 2 workload sources, 3 stations, 6 visible edges, zero card
  overlaps; both sources enter Records Application; exactly one return edge.
- Open source: Lab Results shows 12 arrivals/sec and 29.656ms response.
- Closed source: Clinicians shows 15 users and 45s think time.
- Cache/fan-out: 2 workload sources, 6 stations, 7 visible edges, zero card
  overlaps; SLA met/missed states remain visually distinct.
- Mobile: 390px content equals the 390px viewport in both models; both source
  nodes are present.
- Browser console and page errors: none.

The workload cards are visually distinct from service stations through their
source badge, workload-specific icon, colored leading edge, and different
metrics. Existing service-card density, left-to-right default, pan/zoom/Fit,
and parameter editing remain intact. No actionable P0, P1, or P2 findings
remain.

## In-node parameter editing

- Open workload editor: `C:\Users\Michael Nygard\.codex\visualizations\2026\07\19\019f7c08-55b7-7d83-9c57-90b25b6d69db\inline-edit-workload.png`
- Station demand editor: `C:\Users\Michael Nygard\.codex\visualizations\2026\07\19\019f7c08-55b7-7d83-9c57-90b25b6d69db\inline-edit-station-demands.png`
- Closed workload editor: `C:\Users\Michael Nygard\.codex\visualizations\2026\07\19\019f7c08-55b7-7d83-9c57-90b25b6d69db\inline-edit-closed-workload.png`

### Iteration 6

- [P1] Parameter tuning required leaving the graph for the full drawer.
  - Fix: clicking a workload or service-station card expands an editor inside
    that card. Open workloads expose arrival rate and SLA; closed workloads
    expose population, think time, and SLA; stations expose server count.
- [P1] Visits and service time are class-specific and cannot be represented by
  a single station value.
  - Fix: station editors contain a compact, expandable demand section with one
    colored row per participating workload.
- [P1] Two editing surfaces could drift apart.
  - Fix: inline inputs and the full drawer share the same parameter object;
    browser verification confirmed edits made in a node appear in the drawer
    and survive the next solve.
- [P2] Graph gestures could interfere with number inputs.
  - Fix: node interactions no longer start panning; wheel events over the
    editor neither zoom the graph nor increment number inputs; graph keyboard
    shortcuts ignore editor controls.
- [P2] Editors must remain usable without permanently consuming graph space.
  - Fix: editors layer over the selected card and may extend as a temporary
    popover when station demands are expanded.

### In-node editor verification

- Open workload: arrival and SLA fields present; changing arrival from 100 to
  120/sec updates the source card and dirty state immediately.
- Closed workload: customers, think time, and SLA fields present; changing to
  16 users and 40s updates the source card immediately.
- Station: server count visible directly; Edge Cache demand expansion contains
  both Cache Hits and Cache Misses with visits and service-time inputs.
- Synchronization: the drawer reflected inline arrival `120` and service time
  `0.0005`; solving cleared dirty state and closed the inline editor.
- Interaction: wheel isolation passed; expanded graph had zero card overlaps.
- Mobile: 390px content equals the 390px viewport and the inline editor opens.
- Browser console and page errors: none.

The graph retains its left-to-right default, compact closed-card state, and
existing drawer. The inline surface uses the established colors, typography,
validation, stale-result messaging, and solve lifecycle. No actionable P0,
P1, or P2 findings remain.

### Iteration 7: spatial stability

- Stable workload editor: `C:\Users\Michael Nygard\.codex\visualizations\2026\07\19\019f7c08-55b7-7d83-9c57-90b25b6d69db\inline-edit-stable-workload.png`
- Stable station editor: `C:\Users\Michael Nygard\.codex\visualizations\2026\07\19\019f7c08-55b7-7d83-9c57-90b25b6d69db\inline-edit-stable-station.png`
- [P1] Opening an editor changed zoom, panning translation, and graph ranks,
  breaking the user's spatial memory of the network.
  - Fix: removed all editor-triggered viewport and layout operations. The
    editor is now an absolutely positioned layer attached to the selected card;
    expanding demands changes only that layer.
- Verification captured the scene transform and every node's transform before
  editing, after opening a workload, after closing it, and after opening station
  demands. All four snapshots were exactly equal. Browser errors: none.

final result: passed
