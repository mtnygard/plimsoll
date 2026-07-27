# Telemetry-Assisted Model Discovery

Status: implemented foundation and source adapters

## Summary

Telemetry-Assisted Model Discovery helps an analyst turn bounded observability
data into an explainable, editable Plimsoll model without manually transcribing
every resource, workload, visit count, arrival rate, and service demand.

The feature creates a local analysis study, imports telemetry into that study,
derives the facts that can be calculated reliably, exposes gaps and ambiguity,
and guides the analyst to a valid schema-v2 baseline model and first solve.
Every model input remains traceable as measured, derived, assumed, or missing.

This is an analyst workflow, not an operational observability service. Plimsoll
does not continuously receive, retain, or monitor telemetry.

## Problem

Creating a useful queueing model from an observed system requires several kinds
of work:

- Find the workloads and service resources that matter to the question.
- Reconstruct workload-specific participation and visits from traces.
- Align request, utilization, capacity, and latency observations to one
  representative operating window.
- Translate observability terminology and units into the Plimsoll model contract.
- Distinguish service demand from observed response time and downstream delay.
- Resolve facts that telemetry cannot identify, such as model boundaries,
  workload type, resource kind, and service demand allocation across classes.
- Preserve enough evidence and rationale for another analyst to understand or
  revise the model later.

Today that work happens outside Plimsoll and ends with one hand-authored model
file. The resulting model may be useful, but its evidence, rejected
alternatives, assumptions, and derivation history are easily lost.

## Product promise

Turn a representative telemetry window into a trustworthy first solve in
minutes, with every inferred model value showing where it came from and every
assumption remaining under analyst control.

The feature optimizes for time to a trusted model, not for the number of source
connectors or the percentage of fields filled automatically.

## Target users and jobs

The primary user is a performance engineer, SRE, architect, or experienced
developer who understands the observed system but may not want to build a
queueing model from scratch.

The principal jobs are:

- Establish a defensible baseline from a load test or operating window.
- Discover which services and workloads should participate in the model.
- Identify missing information before relying on model results.
- Explore whether reasonable assumptions change stability or bottleneck
  conclusions.
- Hand a valid baseline into Plimsoll's existing tune, solve, simulation, and
  future scenario-comparison workflows.

## Product principles

### Remain an analyst's toolkit

- Import bounded artifacts or execute explicit, read-only source queries.
- Do not expose an OTLP receiver, run a background collector, or become a
  telemetry retention service.
- Keep studies as local, inspectable, Git-friendly files.
- Never store source credentials in a study, model, or provenance artifact.

### Evidence before automation

- Calculate values deterministically whenever the evidence supports a known
  formula.
- Show source, window, units, coverage, aggregation, and derivation for every
  calculated value.
- Do not use AI to perform arithmetic or parameter fitting that deterministic
  code can perform.
- Do not hide missing required fields behind defaults.

### Models remain strong, portable artifacts

- An incomplete discovery artifact may contain gaps and alternatives.
- A model artifact must be a valid, standalone schema-v2 model.
- The generated model must remain usable by the existing solve and simulation
  runners without its surrounding study.
- Provenance and assumption history live beside the model rather than as
  undocumented model keys.

### The analyst owns assumptions

- Agent suggestions never silently change measured evidence or an accepted
  baseline.
- Every proposed assumption can be accepted, edited, rejected, or replaced.
- Prefer plausible ranges and alternatives over falsely precise guesses.
- Preserve the decision and its rationale in the study.

## Study artifacts

The feature introduces a study as the container for related analysis artifacts:

```text
study/
  study.edn
  imports/
  evidence/
  discovery/
  assumptions/
  models/
  scenarios/
  runs/
  reports/
```

Study schema v1 is defined in `resources/plimsoll/study-schema-v1.edn`. Typed
artifacts use immutable numbered filenames, while imports use content-addressed
SHA-256 filenames. The artifact boundaries are:

| Artifact | Purpose |
| --- | --- |
| Import | Original bounded OTel export or recorded source-query result. |
| Evidence | Normalized observations, discovered entities, relationships, units, coverage, and source lineage. |
| Discovery | Candidate resources, workloads, topology, mappings, gaps, and alternatives. |
| Assumptions | Analyst decisions and optional agent proposals, including ranges, rationale, and supporting evidence. |
| Baseline model | Valid schema-v2 model representing the accepted operating point. |
| Variant | Structurally different modeling interpretation, kept separate from the accepted baseline. |
| Scenario factor | Reusable load, capacity, visit, or service-behavior change applied after baseline creation. |
| Case | Named combination of a model and scenario factors. |
| Run | Reproducible solve or simulation result for one resolved case. |
| Report | Decision-oriented output generated from the complete study. |

The ingestion feature is responsible for imports through baseline creation and
the first run. It may create proposed variants or uncertainty-derived scenario
factors, but full case management, comparison, and report generation are
downstream capabilities.

## Source strategy

### 1. OpenTelemetry import

OpenTelemetry is the first and canonical ingestion contract.

The initial source workflow imports an analyst-provided OTLP JSON or JSONL
capture, or another explicitly supported OTel export package. It does not
listen for OTLP traffic.

OTel traces and metrics play complementary roles:

- Traces identify root operations, service participation, parent-child
  relationships, visits, retries, and observed latency.
- Metrics identify throughput, utilization, active capacity, and other
  time-series measurements required for service-demand estimation.
- Resource and span attributes provide candidate names and grouping dimensions.

Trace sampling, missing resource attributes, incomplete spans, metric
cardinality loss, and mismatched time windows must be detected and surfaced as
data-quality limitations.

### 2. Dynatrace discovery

Dynatrace is the first source-specific connector because it can provide retained
topology, spans, services, and metrics in one analyst-selected scope.

The connector:

- Runs only when requested by the analyst.
- Uses read-only queries for a specific environment, scope, and time window.
- Queries current Smartscape/Grail and DQL surfaces rather than relying on
  continuous synchronization.
- Records query text, scope, time window, result metadata, and coverage in the
  study.
- Normalizes its results into the same evidence contract used by OTel imports.
- Never writes credentials into study artifacts.

Dynatrace's complete service graph is discovery evidence, not automatically an
analytic route. Workload-rooted traces determine class participation and
visits; the analyst confirms ambiguous boundaries and shared-service treatment.

### 3. Later sources

Prometheus follows Dynatrace as a metrics-oriented adapter. It is most useful
for parameter discovery or refreshing an existing topology because metrics
alone generally cannot recover workload-specific routes and visits.

InfluxDB, Grafana-mediated access, Datadog, and other platforms can follow once
the normalized evidence and connector contracts have proven stable.

## Core workflow

### 1. Create or open a study

The analyst creates a study for one performance or capacity question. Existing
single model files remain supported and can be opened as an ad hoc study.

### 2. Import observations

The analyst chooses an OTel artifact or explicitly connects to a supported
read-only source. The original artifact or query result is preserved unchanged.

### 3. Choose scope and operating point

The analyst selects:

- Environment, service set, or other source scope.
- Analysis time window.
- Representative, peak, or custom operating point.
- Candidate root operations or transaction types.

All observations used together must be aligned to the same operating point.

### 4. Extract deterministic evidence

Plimsoll normalizes signals, corrects known counter behavior, derives supported
values, and records data-quality diagnostics. Deterministic extraction completes
before any agent assistance.

### 5. Review discovery

The analyst reviews candidate workloads, resources, relationships, class
participation, and values. Full discovered topology may inform GUI edges, but
display edges never become analytic routing inputs by themselves.

### 6. Resolve gaps and assumptions

The analyst resolves required unknowns manually or invokes the optional model
completion assistant. Unresolved decisions are ordered by weak evidence and
high sensitivity to stability, bottlenecks, response time, or throughput.

### 7. Materialize the baseline

Accepted discovery and assumptions produce a clean schema-v2 model. The
baseline is new or explicitly versioned; importing telemetry never silently
overwrites an existing accepted model.

### 8. Validate and run

Plimsoll validates and solves the model, then presents results in this order:

1. `valid`
2. process outcome and requested checks
3. `stable`
4. `approximate`
5. `checks`
6. `warnings`
7. bottleneck
8. class and resource metrics

An unstable model is a finding, not an ingestion failure. Approximate results
must remain conspicuous.

### 9. Review discrepancies

Observed response, throughput, and utilization are compared with model output
where meaningful. The analyst can revise assumptions, create an alternative
variant, or preserve a plausible range as scenario factors.

## Evidence classification

Every candidate model field has one primary evidence state:

| State | Meaning |
| --- | --- |
| Measured | Present directly in an imported signal or source result. |
| Derived | Calculated deterministically from measured evidence. |
| Assumed | Chosen by the analyst or accepted from an agent proposal. |
| Missing | Required or useful information that remains unresolved. |

Evidence state is not an AI confidence score. Coverage, source quality,
derivation method, sensitivity, and alternatives provide more useful trust
signals than a nominal probability.

## Mapping observations to schema v2

| Model field | Preferred evidence | Policy |
| --- | --- | --- |
| `:resources` | OTel service and dependency identities, or Dynatrace entities and workload-rooted relationships | Suggest candidates; analyst confirms model boundaries. |
| `:classes` | Root server spans, transaction names, or explicitly selected operations | Normalize high-cardinality names and require analyst confirmation. |
| `:arrival-rate` | Completed-request counter over the selected window | Derive after handling resets, gaps, and consistent units. |
| `:servers` | Time-aligned active instances, workers, or capacity | Derive when semantics are clear; flag autoscaling within the window. |
| `:route` | Workload-rooted trace relationships | Metrics or platform-wide topology alone are insufficient. |
| `:visits` | Mean completed calls or spans per root transaction | Account for sampling, retries, and partial traces. |
| Demand or `:service-time` | Busy server time divided by completed throughput, or another explicit demand measurement | Never substitute observed response latency. |
| `:type` | Explicit workload semantics and population evidence | Default suggestion may be open; closed requires population and think-time evidence. |
| `:kind` | Knowledge of contention and service behavior | Analyst confirmation required for `:queue`, `:delay`, or `:msc`. |
| `:response-time-sla` | Existing SLO or analyst input | Never reinterpret observed latency as the objective. |
| `:edges` | Complete discovered topology | Display only; never changes analytic load or participation. |
| `:time-unit` | Source units normalized across all observations | Default to seconds when practical and reject inconsistent conversions. |

For multiple classes sharing one resource, aggregate utilization does not by
itself identify class-specific service demand. The feature must either obtain
class-attributable evidence, use a bounded calibration method with explicit
constraints, or leave the allocation unresolved.

## Optional model completion assistant

The assistant operates after deterministic discovery and before baseline
acceptance. It is a bounded model-completion tool rather than an autonomous
model author.

It may:

- Suggest which services to collapse or exclude.
- Propose resource kinds and workload classifications.
- Offer topology or demand-allocation alternatives.
- Identify evidence that would resolve an ambiguity.
- Convert an uncertain value into low, expected, and high proposals.
- Invoke deterministic calibration and sensitivity analysis.
- Explain discrepancies between observed and modeled results.

Each proposal contains:

- Target model field or structural decision.
- Proposed value, range, or alternatives.
- Evidence references.
- Derivation or reasoning.
- Material limitations.
- Sensitivity or likely effect on model conclusions.
- Analyst disposition: accepted, edited, rejected, or unresolved.

The assistant must not:

- Change measured evidence.
- Treat end-to-end latency as service demand.
- Infer a closed workload without population evidence.
- Promote a draft to an accepted baseline.
- Bypass schema validation or solver warnings.
- Invent precision when only a range is defensible.
- Send raw telemetry or sensitive attributes to an external model without an
  explicit preview and analyst approval.

The entire workflow remains usable without an AI provider.

## Scenario handoff

The feature produces one accepted baseline model. It may also propose:

- Structural variants for competing model interpretations.
- Low, expected, and high scenario factors for unresolved numeric ranges.
- Initial load, capacity, or service-behavior factors suggested by the observed
  operating window.

Scenarios remain separate from the schema-v2 baseline. A scenario resolver
later applies ID-based, domain-aware overrides and produces a concrete valid
model for each case. Generic deep merging and vector-position patches are not
acceptable because they can silently target the wrong resource or class.

## MVP scope

The first usable release includes:

- Local study creation.
- Import of one documented OTel trace-and-metric export package.
- Immutable preservation of the source import.
- Normalized evidence and provenance artifacts.
- Root-operation, resource, topology, and visit discovery from traces.
- Arrival, capacity, utilization, and supported demand derivation from metrics.
- Data-quality and sampling diagnostics.
- Manual discovery and assumption review.
- Generation of one valid schema-v2 baseline model.
- Immediate validation and first analytic solve.
- Observed-versus-modeled review for supported metrics.
- Reusable import and mapping decisions within the study.

The assistant is added only after the manual completion path and evidence
contract work end to end. Dynatrace then reuses the same study, evidence,
discovery, and assumption contracts.

## Delivery sequence

1. Define the study vocabulary, artifact lineage, and provenance contracts.
2. Implement OTel import and deterministic evidence normalization.
3. Implement manual discovery review, baseline generation, and first solve.
4. Add structured assumption proposals and optional agent assistance.
5. Add read-only Dynatrace discovery through Smartscape/Grail and DQL.
6. Add Prometheus and other metrics-oriented adapters.
7. Add richer variant, scenario, case, comparison, and study-report workflows.

## Acceptance criteria

- Plimsoll imports a bounded OTel artifact without starting a network listener or
  background telemetry service.
- The original import is preserved unchanged and every normalized observation
  identifies its source.
- Every candidate model field is classified as measured, derived, assumed, or
  missing.
- Derived fields expose their formula, units, time window, and evidence.
- No discovery artifact is presented as a valid model while required fields are
  unresolved.
- The accepted baseline conforms to schema v2 and works with the existing solve
  runner as a standalone file.
- The first solve exposes validity, stability, approximation, checks, warnings,
  bottleneck, and class metrics before the analyst interprets performance.
- Display topology is never treated as analytic routing or participation.
- Existing accepted models are never silently overwritten.
- The manual workflow remains complete when agent assistance is disabled.
- Agent proposals cannot change measured evidence or bypass analyst acceptance,
  schema validation, or solver diagnostics.
- Read-only connector credentials are not persisted in study artifacts.
- Raw or sensitive telemetry is excluded from external agent requests unless
  the analyst explicitly previews and approves it.

## Success measures

- Median time from import to first accepted, valid solve.
- Percentage of studies completed without hand-editing model EDN.
- Percentage of accepted model fields backed by measured or derived evidence.
- Number and sensitivity of unresolved assumptions at baseline acceptance.
- Percentage of studies whose import and mapping decisions are reused for a new
  operating window.
- Analyst correction rate for deterministic mappings and agent suggestions.

## Out of scope

- Continuous telemetry ingestion or monitoring.
- An OTLP receiver or embedded OpenTelemetry Collector.
- Arbitrary unstructured-log understanding in the initial release.
- Silent or fully autonomous model generation.
- Automatic closed-workload inference without population evidence.
- Treating observed latency as service demand.
- Storing source credentials or unrestricted raw telemetry in the study.
- Full scenario-matrix execution, case comparison, and report generation in the
  ingestion MVP.
