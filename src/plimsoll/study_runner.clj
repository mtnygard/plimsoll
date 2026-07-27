(ns plimsoll.study-runner
  "Machine-oriented command line for telemetry-assisted studies."
  (:gen-class)
  (:require [plimsoll.agent :as agent]
            [plimsoll.json :as json]
            [plimsoll.otel :as otel]
            [plimsoll.study :as study]))

(def usage
  (str
   "Plimsoll telemetry-assisted study runner\n\n"
   "Usage:\n"
   "  clojure -M:study init --study DIR --id ID [--title TEXT]\n"
   "  clojure -M:study import-otel --study DIR --traces FILE --metrics FILE --mapping FILE\n"
   "  clojure -M:study status --study DIR\n"
   "  clojure -M:study validate --study DIR\n"
   "  clojure -M:study export-agent-request --study DIR --output FILE\n"
   "  clojure -M:study import-agent-proposals --study DIR --input FILE\n"
   "  clojure -M:study import-dynatrace --study DIR --profile FILE --from INSTANT --to INSTANT\n"
   "  clojure -M:study import-prometheus --study DIR --profile FILE --from INSTANT --to INSTANT\n\n"
   "All successful command output is one JSON object on stdout.\n"))

(defn parse-cli [args]
  (let [command (first args)]
    (when-not command
      (throw (ex-info "A study command is required" {:code :missing-command})))
    (if (#{"-h" "--help" "help"} command)
      {:help true}
      (loop [remaining (next args)
             options {:command (keyword command)}]
        (if-let [option (first remaining)]
          (if (or (= option "-h") (= option "--help"))
            (recur (next remaining) (assoc options :help true))
            (if-not (.startsWith ^String option "--")
              (throw (ex-info (str "Unexpected argument: " option)
                              {:code :unexpected-argument :argument option}))
              (if-let [value (second remaining)]
                (recur (nnext remaining)
                       (assoc options
                              (keyword (subs option 2)) value))
                (throw (ex-info (str option " requires a value")
                                {:code :missing-option-value
                                 :option option})))))
          options)))))

(defn- require-options [options keys]
  (doseq [key keys]
    (when-not (get options key)
      (throw (ex-info (str "--" (name key) " is required")
                      {:code :missing-option :option (str "--" (name key))}))))
  options)

(defn- invalid-input-code? [code]
  (contains?
   #{:missing-command :unexpected-argument :missing-option-value :missing-option
     :unknown-command :study-exists :invalid-study-id :study-not-found
     :import-not-found :empty-mapping :multiple-edn-values :invalid-mapping
     :wrong-signal-type :invalid-trace-jsonl :invalid-metric-jsonl
     :invalid-agent-proposals :unsupported-agent-proposal-schema}
   code))

(defn execute
  "Execute study args without exiting. Returns {:exit-code :output :diagnostic?}."
  [args]
  (try
    (let [{:keys [command help] :as options} (parse-cli args)]
      (if help
        {:exit-code 0 :output {:help usage}}
        (case command
          :init
          (let [{:keys [study id title]} (require-options options [:study :id])
                manifest (study/init-study! study id title)]
            {:exit-code 0
             :output {:schemaVersion 1 :valid true
                      :study (:id manifest)
                      :revision (:revision manifest)
                      :path (str (study/root-path study))}})

          :import-otel
          (let [{:keys [study traces metrics mapping]}
                (require-options options [:study :traces :metrics :mapping])]
            {:exit-code 0 :output (otel/import! study traces metrics mapping)})

          :status
          (let [{:keys [study]} (require-options options [:study])]
            {:exit-code 0 :output (study/status study)})

          :validate
          (let [{:keys [study]} (require-options options [:study])
                result (study/validate-study study)]
            {:exit-code (if (:valid result) 0 2) :output result})

          :export-agent-request
          (let [{:keys [study output]} (require-options options [:study :output])]
            {:exit-code 0 :output (agent/export-request! study output)})

          :import-agent-proposals
          (let [{:keys [study input]} (require-options options [:study :input])]
            {:exit-code 0 :output (agent/import-proposals! study input)})

          :import-dynatrace
          (let [{:keys [study profile from to]}
                (require-options options [:study :profile :from :to])
                import-fn (requiring-resolve 'plimsoll.dynatrace/import!)]
            {:exit-code 0 :output (import-fn study profile from to)})

          :import-prometheus
          (let [{:keys [study profile from to]}
                (require-options options [:study :profile :from :to])
                import-fn (requiring-resolve 'plimsoll.prometheus/import!)]
            {:exit-code 0 :output (import-fn study profile from to)})

          (throw (ex-info (str "Unknown study command: " (name command))
                          {:code :unknown-command :command command})))))
    (catch Exception error
      (let [data (ex-data error)
            code (or (:code data) :study-operation-failed)
            exit-code (cond
                        (#{:revision-conflict :not-ready} code) 4
                        (invalid-input-code? code) 2
                        :else 3)]
        {:exit-code exit-code
         :output {:schemaVersion 1
                  :valid false
                  :errors [(cond-> {:path []
                                    :code code
                                    :message (.getMessage error)}
                             (:errors data) (assoc :details (:errors data))
                             (:line data) (assoc :line (:line data)))]}
         :diagnostic (.getMessage error)}))))

(defn -main [& args]
  (let [{:keys [exit-code output diagnostic]} (execute args)]
    (println (json/encode output))
    (when diagnostic
      (binding [*out* *err*] (println diagnostic)))
    (when (pos? exit-code)
      (System/exit exit-code))))
