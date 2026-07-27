# PDQ Reference Validation

Neil Gunther's PDQ is prior art for Plimsoll's analytic queueing solvers and an
independent numerical reference for static solves. It is not Plimsoll's product
identity, a feature roadmap, or an API-compatibility target.

## Current role

The PDQ catalog acceptance suite protects established static-solver behavior:

```sh
clojure -M:acceptance
```

The suite reads `test/fixtures/pdq_catalog.edn` and compares Plimsoll results
with expected numerical values derived from the public PDQ 7.0.0 R demo
catalog. It covers every public R demo family, using representative points for
plotting and sweep-oriented examples.

The catalog is useful for validating:

- Open product-form queueing networks.
- Exact closed single-class and multiclass MVA for single-server queues and
  delay centers.
- The supported closed single-class, single-resource PDQ MSC/FESC calculation.
- Static throughput, response-time, queue-length, residence-time, and
  utilization results exposed by the source examples.

General closed multiserver and mixed open/closed models remain explicitly
approximate in Plimsoll. Catalog coverage must not be described as proof of
feature-for-feature equivalence with PDQ.

## Goals

- Keep the catalog suite as a stable numerical regression baseline for changes
  to static analytic solvers.
- Preserve the source PDQ file, version, expected values, and comparison
  tolerances for every catalog case.
- Add cases when a solver change introduces a newly supported static model
  shape or exposes a previously unchecked result category.
- Retain accurate technical terms such as PDQ MSC/FESC, PDQ catalog fixtures,
  and the PDQ-flavored pure builder helpers where they describe actual lineage
  or behavior.
- Test Plimsoll-specific capabilities—simulation, telemetry-assisted
  discovery, browser review, and machine-readable execution—against their own
  contracts rather than against PDQ.

## Non-goals

- Global-state compatibility with the PDQ C or R APIs.
- Textual compatibility with PDQ reports.
- Exhaustive reproduction of every plotted sweep point.
- Treating PDQ's model coverage as the boundary of Plimsoll's roadmap.

See [PDQ Catalog Acceptance Fixtures](acceptance/pdq-catalog-fixtures.md) for
fixture provenance, schema, and maintenance instructions.
