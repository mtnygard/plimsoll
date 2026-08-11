# Plimsoll Schemas

This directory contains the public, machine-readable contracts used by
Plimsoll models and telemetry-assisted discovery.

- [`plimsoll/model-schema-v3.edn`](plimsoll/model-schema-v3.edn) defines the
  canonical standalone queueing and layered model format.
- [`plimsoll/model-schema-v2.edn`](plimsoll/model-schema-v2.edn) defines the
  compatibility contract for existing ordinary queueing models.
- [`plimsoll/otel-mapping-schema-v1.edn`](plimsoll/otel-mapping-schema-v1.edn)
  defines OpenTelemetry mapping configuration.
- [`plimsoll/study-schema-v1.edn`](plimsoll/study-schema-v1.edn) defines study
  artifacts, evidence, assumptions, and invariants.

`schemas/` is included on the development classpath and copied into standalone
builds. The `plimsoll/` subdirectory preserves classpath resource names such as
`plimsoll/model-schema-v2.edn`.
