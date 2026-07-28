# Dynatrace Notebook Extraction

The repository includes an importable Dynatrace notebook for analysts who want
to inspect and download the evidence used to create a Plimsoll model:

[`../examples/dynatrace/model-extraction-notebook.json`](../examples/dynatrace/model-extraction-notebook.json)

The notebook is an analyst-guided extraction aid. It explains Plimsoll concepts
before asking the analyst to choose scope, workload classes, resources, routes,
service demand, or capacity.

## Compatibility

The example targets:

- Dynatrace notebook document schema 7.
- Latest Dynatrace with the Notebooks app.
- Grail metrics and retained spans.
- Smartscape on Grail.

It was reviewed against Dynatrace documentation on 2026-07-28. Dynatrace metric
and attribute availability still depends on tenant configuration,
instrumentation, service detection, retention, licensing, and permissions.
Kubernetes sections intentionally return no rows for non-Kubernetes workloads.

The JSON structure is validated in this repository. DQL execution cannot be
validated without a suitably instrumented Dynatrace tenant. When the example is
verified in a tenant, import it, run every applicable section, export it again,
and compare the round-tripped document before updating the review date.

## Import and use

1. In Latest Dynatrace, open **Notebooks**.
2. Select **All notebooks**.
3. Select **Upload**.
4. Choose `examples/dynatrace/model-extraction-notebook.json`.
5. Set the notebook-level timeframe in the header.
6. Apply a notebook-level segment for the intended system boundary.
7. Run sections from top to bottom.
8. Download tabular results as raw CSV and timeseries or spans as JSON.
9. Preserve the exact timeframe, segment, query text, query warnings, and
   analyst changes in an extraction manifest.

The notebook has no section-specific timeframe or segment overrides. All DQL
sections inherit the notebook-level selections. The default timeframe is the
last two hours.

## Query limits and sensitive data

Each DQL section has a 10 GB read limit. Sampling is disabled because sampled
results must not be mistaken for complete evidence. Start with a short
timeframe and narrow segment. If a query reaches its limit:

1. Narrow the service, endpoint, cluster, namespace, or other scope.
2. Split the observation window into contiguous, non-overlapping slices.
3. Record every slice and filter in the manifest.
4. Increase the limit only after reviewing query consumption and tenant policy.

Span-query cost is based on retained data scanned in Dynatrace subscription
models where trace queries are billable. See Dynatrace's
[trace query consumption documentation](https://docs.dynatrace.com/docs/license/capabilities/traces/dps-traces-query)
and
[notebook query-limit documentation](https://docs.dynatrace.com/docs/analyze-explore-automate/dashboards-and-notebooks/edit-visualizations/visualization-record-list).

Raw spans and topology can expose URLs, host names, database names, messaging
destinations, process identifiers, and tenant-specific topology. Remove
unneeded fields, follow organizational handling requirements, and never commit
tenant exports, access tokens, client IDs, or client secrets to this
repository.

## Manual notebook or automated connector?

Use the notebook when:

- An analyst needs a transparent, interactive first look at the evidence.
- OAuth client credentials for the Plimsoll connector are unavailable.
- The system boundary or workload-class interpretation is still being
  explored.
- Raw extracts need to be reviewed with a Dynatrace administrator or system
  owner before model authoring.

Use Plimsoll's Dynatrace connector when:

- The extraction should be repeatable from the command line.
- An explicit UTC interval and reviewed DQL profile already exist.
- Results should be normalized directly into a versioned Plimsoll study.
- OAuth client credentials can be supplied through environment variables.

The connector workflow is:

```powershell
clojure -M:study import-dynatrace `
  --study studies/checkout `
  --profile dynatrace-profile.edn `
  --from 2026-07-28T13:00:00Z `
  --to 2026-07-28T14:00:00Z
```

Notebook downloads are evidence for analyst review; they are not a substitute
for a connector profile and are not imported automatically by
`import-dynatrace`. Both workflows must follow the same policies:

- Align all evidence to one operating point.
- Treat platform-wide topology as discovery evidence, not analytic routing.
- Derive routes and visits from workload-rooted traces.
- Never substitute observed response latency for service time.
- Record measured, derived, assumed, and missing values distinctly.

## Maintaining the example

When updating the notebook:

1. Use the current documented Dynatrace notebook schema.
2. Keep section IDs unique UUIDs.
3. Do not add credentials, tenant IDs, service names, or fixed absolute
   timeframes.
4. Do not add section-level timeframe or segment overrides.
5. Keep read limits explicit and sampling disabled unless sampling is explained
   as part of the study.
6. Validate the JSON structure and unique section IDs.
7. Run the repository test suite.
8. When tenant access is available, perform an import, query, export, and
   re-import round trip.

