(ns plimsoll.simulation-runner
  "Command-line runner for time-varying simulations."
  (:gen-class)
  (:require [plimsoll.json :as json]
            [plimsoll.model :as model]
            [plimsoll.simulation :as simulation]
            [plimsoll.simulation-experiment :as experiment]
            [plimsoll.simulation-export :as export]
            [plimsoll.timeline :as timeline]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def usage
  (str "Plimsoll simulation runner\n\n"
       "Usage: clojure -M:simulate --model MODEL.edn [options]\n\n"
       "  --duration N             Override run duration\n"
       "  --sample-period N        Override metric bucket width\n"
       "  --warm-up N              Override warm-up duration\n"
       "  --seed HEX               128-bit hexadecimal seed\n"
       "  --replications N         Independent replications (default 1)\n"
       "  --min-replications N     Minimum before precision stopping (default 5)\n"
       "  --threads N              Parallel replication workers\n"
       "  --confidence P           Confidence level (default 0.95)\n"
       "  --relative-error P       Stop at this relative CI half-width\n"
       "  --max-events N           Per-replication event budget\n"
       "  --max-wall-time-ms N     Total wall-clock budget in milliseconds\n"
       "  --start-time INSTANT     ISO-8601 wall-clock origin\n"
       "  --display-time-zone ZONE IANA zone for human-readable labels\n"
       "  --time-unit UNIT         milliseconds|seconds|minutes|hours\n"
       "  --format json|edn|csv|png  Default json\n"
       "  --view summary|full      Include node/class curves with full\n"
       "  --class ID               Include one class; repeatable\n"
       "  --resource ID            Include one resource; repeatable\n"
       "  --output PATH            Required for csv and png\n"
       "  -h, --help\n"))

(defn- parse-number [option value]
  (try
    (let [number (Double/parseDouble value)]
      (when-not (Double/isFinite number) (throw (Exception.)))
      number)
    (catch Exception _
      (throw (ex-info (str option " requires a finite number") {:code :invalid-option})))))

(defn- parse-positive-long [option value]
  (let [number (parse-number option value)]
    (when-not (and (pos? number) (== number (Math/floor number)))
      (throw (ex-info (str option " requires a positive integer") {:code :invalid-option})))
    (long number)))

(defn- parse-timeline-option [option value normalize]
  (when-not value
    (throw (ex-info (str option " requires a value") {:code :invalid-option})))
  (try
    (normalize value)
    (catch Exception error
      (throw (ex-info (str option " is invalid: " (.getMessage error))
                      {:code :invalid-option} error)))))

(defn parse-cli [args]
  (loop [remaining (seq args) options {:format :json :view :summary :classes [] :resources []}]
    (if-let [arg (first remaining)]
      (let [value (second remaining)]
        (case arg
          ("-h" "--help") (recur (next remaining) (assoc options :help true))
          ("-m" "--model") (if value (recur (nnext remaining) (assoc options :model-path value))
                                (throw (ex-info "--model requires a path" {:code :invalid-option})))
          "--duration" (recur (nnext remaining) (assoc options :duration (parse-number arg value)))
          "--sample-period" (recur (nnext remaining) (assoc options :sample-period (parse-number arg value)))
          "--warm-up" (recur (nnext remaining) (assoc options :warm-up (parse-number arg value)))
          "--seed" (if value (recur (nnext remaining) (assoc options :seed value))
                       (throw (ex-info "--seed requires hexadecimal text" {:code :invalid-option})))
          "--replications" (recur (nnext remaining)
                                   (assoc options :replications (parse-positive-long arg value)))
          "--min-replications" (recur (nnext remaining)
                                       (assoc options :min-replications (parse-positive-long arg value)))
          "--threads" (recur (nnext remaining)
                              (assoc options :threads (parse-positive-long arg value)))
          "--confidence" (recur (nnext remaining)
                                 (assoc options :confidence (parse-number arg value)))
          "--relative-error" (recur (nnext remaining)
                                     (assoc options :relative-error (parse-number arg value)))
          "--max-events" (recur (nnext remaining)
                                 (assoc options :max-events (parse-positive-long arg value)))
          "--max-wall-time-ms" (recur (nnext remaining)
                                       (assoc options :max-wall-time-ms (parse-number arg value)))
          "--start-time" (recur (nnext remaining)
                                (assoc options :start-time
                                       (parse-timeline-option arg value timeline/normalize-start-time)))
          "--display-time-zone" (recur (nnext remaining)
                                       (assoc options :display-time-zone
                                              (parse-timeline-option arg value timeline/normalize-zone)))
          "--time-unit" (if (#{"milliseconds" "seconds" "minutes" "hours"} value)
                          (recur (nnext remaining) (assoc options :time-unit (keyword value)))
                          (throw (ex-info "--time-unit must be milliseconds, seconds, minutes, or hours"
                                          {:code :invalid-option})))
          "--format" (if (#{"json" "edn" "csv" "png"} value)
                       (recur (nnext remaining) (assoc options :format (keyword value)))
                       (throw (ex-info "--format must be json, edn, csv, or png" {:code :invalid-option})))
          "--view" (if (#{"summary" "full"} value)
                     (recur (nnext remaining) (assoc options :view (keyword value)))
                     (throw (ex-info "--view must be summary or full" {:code :invalid-option})))
          "--output" (if value (recur (nnext remaining) (assoc options :output value))
                         (throw (ex-info "--output requires a path" {:code :invalid-option})))
          "--class" (if value (recur (nnext remaining) (update options :classes conj value))
                        (throw (ex-info "--class requires an identifier" {:code :invalid-option})))
          "--resource" (if value (recur (nnext remaining) (update options :resources conj value))
                           (throw (ex-info "--resource requires an identifier" {:code :invalid-option})))
          (throw (ex-info (str "Unknown option: " arg) {:code :invalid-option}))))
      options)))

(defn- write-text! [path text]
  (with-open [writer (io/writer path)] (.write writer text)))

(defn- id-name [id]
  (cond (keyword? id) (name id) (symbol? id) (name id) :else (str id)))

(defn- select-ids [values requested]
  (if (seq requested)
    (into {} (filter (fn [[id _]] (contains? (set requested) (id-name id))) values))
    values))

(defn- filter-result [result options]
  (let [filter-scopes
        (fn [scopes]
          (let [nodes (select-ids (:nodes scopes) (:resources options))]
            (assoc scopes
                   :classes (select-ids (:classes scopes) (:classes options))
                   :tasks (select-ids (:tasks scopes) (:resources options))
                   :nodes (into {}
                                (for [[id metrics] nodes]
                                  [id (if (:classes metrics)
                                        (update metrics :classes select-ids
                                                (:classes options))
                                        metrics)])))))]
    (-> result
        (update :summary filter-scopes)
        (update :series #(mapv filter-scopes %)))))

(defn- validation-output [read-result format]
  (let [value {:schemaVersion model/schema-version :valid false
               :errors (:errors read-result) :warnings (:warnings read-result)}]
    (if (= format :edn) (pr-str value) (json/encode value))))

(defn- failure-output [error]
  (let [data (ex-data error)
        diagnostic (cond-> {:code (or (:code data) :simulation-failed)
                            :message (.getMessage error)}
                     (:path data) (assoc :path (:path data))
                     (contains? data :time) (assoc :time (:time data))
                     (contains? data :value) (assoc :value (:value data))
                     (contains? data :sample) (assoc :sample (:sample data)))]
    (json/encode {:schemaVersion model/schema-version :valid false :errors [diagnostic]})))

(defn execute [args]
  (try
    (let [options (parse-cli args)]
      (cond
        (:help options) {:exit-code 0 :output usage}
        (nil? (:model-path options)) {:exit-code 2 :output "--model is required"}
        (and (#{:csv :png} (:format options)) (nil? (:output options)))
        {:exit-code 2 :output "--output is required for csv and png"}
        :else
        (let [read-result (model/read-model (:model-path options))]
          (if-not (:valid? read-result)
            {:exit-code 2 :output (validation-output read-result (:format options))}
            (let [experiment? (or (> (long (or (:replications options) 1)) 1)
                                  (contains? options :relative-error))
                  result (filter-result
                          ((if experiment? experiment/run simulation/simulate)
                           (:model read-result) options)
                          options)
                  format (:format options)
                  rendered (case format
                             :json (export/json-result result)
                             :edn (export/edn-result result)
                             :csv (export/csv-result result)
                             :png nil)]
              (case format
                :png (export/write-png! result (:output options))
                (:csv :json :edn) (when-let [path (:output options)] (write-text! path rendered)))
              {:exit-code 0 :output (if (:output options) "" rendered)})))))
    (catch clojure.lang.ExceptionInfo error
      {:exit-code (if (= :invalid-option (:code (ex-data error))) 2 3)
       :output (if (= :invalid-option (:code (ex-data error)))
                 (str "Simulation error: " (.getMessage error))
                 (failure-output error))})
    (catch Exception error
      {:exit-code 3 :output (str "Simulation error: " (.getMessage error))})))

(defn -main [& args]
  (let [{:keys [exit-code output]} (execute args)]
    (when-not (str/blank? output)
      ((if (zero? exit-code) println #(binding [*out* *err*] (println %))) output))
    (when (pos? exit-code) (System/exit exit-code))))
