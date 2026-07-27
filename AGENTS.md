# Plimsoll Agent Instructions

For model-authoring tasks, read `docs/agent-quickstart.md` first. Use
`resources/plimsoll/model-schema-v2.edn` as the field-level contract; do not infer
model keys from UI code.

Preferred workflow:

1. Generate or edit a data-only EDN model.
2. Run `clojure -M:solve --model PATH --format json --view summary`.
3. Check `valid`, `stable`, `approximate`, `warnings`, and `checks` before
   reporting performance metrics.
4. Use `--view full` only when node-level evidence is needed.
5. Run `clojure -M:test` after changing Clojure source, schemas, examples, or
   documented runner behavior.

Keep stdout from the solve runner machine-readable. Send diagnostics to stderr.
Do not treat GUI `:edges` or class `:entry` as analytic routing inputs.
