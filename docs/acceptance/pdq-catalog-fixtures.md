# PDQ Catalog Acceptance Fixtures

The acceptance harness compares Plimsoll solver output with numerical results
from PDQ catalog examples encoded as EDN.

Run it with:

```sh
clojure -M:acceptance
```

The default fixture file is:

```text
test/fixtures/pdq_catalog.edn
```

## Fixture Schema

```clojure
{:catalog :pdq-public-catalog
 :source {:url "https://..."
          :retrieved-at "YYYY-MM-DD"}
 :examples
 [{:id :example-id
   :source {:pdq-file "examples/..."
            :pdq-language :r
            :pdq-version "7.0.0"}
   :tolerance {:absolute 1.0e-6
               :relative 1.0e-6}
   :model {:plimsoll/schema-version 2
           :id :example-id
           :resources [{:id :cpu :servers 1 :kind :queue}]
           :classes [{:id :work
                      :type :open
                      :arrival-rate 1.0
                      :route [:cpu]
                      :demands {:cpu 0.1}}]}
   :expected {:classes {:work {:throughput 1.0
                               :response-time 0.111111}}
              :nodes {:cpu {:utilization 0.1}}}}]}
```

The harness only compares numeric leaves under `:expected`. This allows each
catalog case to start with the PDQ metrics it exposes, then grow over time as
more report fields are parsed.

## Populating From Public PDQ Examples

1. Download the public PDQ distribution or example catalog.
2. Run each original PDQ example with its native PDQ implementation.
3. Capture the PDQ report output and record the source file, PDQ version, and
   command used.
4. Translate the PDQ model definition into the `:model` EDN shape used by
   Plimsoll.
5. Copy the numerical PDQ report values into `:expected`.
6. Run `clojure -M:acceptance`.

The current `test/fixtures/pdq_catalog.edn` file is populated from the public
PDQ 7.0.0 R demo catalog. Loop-heavy demos are represented with multiple
acceptance points rather than every plotted point:

- `mm1.R`
- `mm1n.R`
- `mmm.R`
- `spamcan.R`
- `multiwo.R`
- `bookstore.R`
- `passport.R`
- `ebiz.R`
- `httpd.R`
- `allen.R`
- `cloud.R` representative MSC/FESC load points
- `DBcluster.R`
- `diskoptim.R` representative optimization points
- `moreq.R` representative queue-count sweep points
- `morez.R` representative think-time sweep points
- `vmware.R`

Together these fixtures cover every public R demo family bundled in the PDQ
7.0.0 source distribution. Add more points to sweep-style demos when changing
solver internals.

## Exit Codes

- `0`: every numeric expectation matched.
- `1`: one or more numerical mismatches, or the fixture has no examples.
- `2`: fixture file is missing.
