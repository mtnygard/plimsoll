# Plimsoll Tools

This directory contains maintained, user-facing utilities that help analysts
work with Plimsoll but are not part of the core runtime.

Suitable contents include:

- Importable notebooks for observability and analysis platforms.
- Telemetry extraction and conversion utilities.
- Data preparation and validation helpers.
- Integration-specific artifacts used before or alongside Plimsoll.

Repository conventions:

- Put runnable Plimsoll model files in `examples/`.
- Put packaged web GUI assets in `resources/`.
- Put public machine-readable contracts in `schemas/`.
- Put contributor-only build or development utilities in `dev/`.
- Organize tools by integration or purpose, such as `tools/dynatrace/`.
- Do not commit credentials, tenant identifiers, or extracted operational data.

## Dynatrace

[`dynatrace/model-extraction-notebook.json`](dynatrace/model-extraction-notebook.json)
is an importable Dynatrace notebook for analyst-guided model evidence
extraction. See
[`../docs/dynatrace-notebook-extraction.md`](../docs/dynatrace-notebook-extraction.md)
for compatibility, usage, security, and maintenance guidance.
