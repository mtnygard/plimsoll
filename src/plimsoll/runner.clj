(ns plimsoll.runner
  "Headless, machine-oriented model validation and solving."
  (:gen-class)
  (:require [plimsoll.core :as pdq]
            [plimsoll.json :as json]
            [plimsoll.model :as model]
            [clojure.string :as str]))

(def usage
  (str "Plimsoll headless model runner\n\n"
       "Usage:\n"
       "  clojure -M:solve --model MODEL.edn [options]\n"
       "  clojure -M:solve --model - [options]\n"
       "  clojure -M:solve --template open|closed|mixed|msc --format edn\n\n"
       "Options:\n"
       "  -m, --model PATH                  EDN model path, or - for stdin\n"
       "      --validate                    Validate without solving\n"
       "      --format json|edn             Output format; default json\n"
       "      --view summary|full           Result detail; default summary\n"
       "      --template TYPE               Emit a starter model\n"
       "      --require-stable              Fail checks when unstable\n"
       "      --require-exact               Fail checks when approximate\n"
       "      --max-utilization-per-server N\n"
       "      --max-response-time CLASS=N\n"
       "      --min-throughput CLASS=N\n"
       "  -h, --help                        Show this help\n"))

(def templates
  {"open"
   {:plimsoll/schema-version 3
    :model/type :queueing
    :id :open-service
    :resources [{:id :cpu}]
    :classes [{:id :requests :type :open :arrival-rate 20.0 :route [:cpu]
               :demands {:cpu 0.010}}]}

   "closed"
   {:plimsoll/schema-version 3
    :model/type :queueing
    :id :interactive-system
    :resources [{:id :application} {:id :database}]
    :classes [{:id :users :type :closed :customers 20 :think-time 5.0
               :route [:application :database]
               :demands {:application 0.020 :database 0.040}}]}

   "mixed"
   {:plimsoll/schema-version 3
    :model/type :queueing
    :id :mixed-system
    :resources [{:id :application}]
    :classes [{:id :external-requests :type :open :arrival-rate 10.0
               :route [:application]
               :demands {:application 0.010}}
              {:id :interactive-users :type :closed :customers 10 :think-time 5.0
               :route [:application]
               :demands {:application 0.020}}]}

   "msc"
   {:plimsoll/schema-version 3
    :model/type :queueing
    :id :thread-pool
    :resources [{:id :threads :kind :msc :servers 8}]
    :classes [{:id :virtual-users :type :closed :customers 20 :think-time 0.250
               :route [:threads]
               :demands {:threads 0.080}}]}})

(defn- parse-number [option value]
  (try
    (let [number (Double/parseDouble value)]
      (when-not (Double/isFinite number)
        (throw (Exception.)))
      number)
    (catch Exception _
      (throw (ex-info (str option " requires a finite number")
                      {:code :invalid-option-value :option option :value value})))))

(defn- parse-non-negative-number [option value]
  (let [number (parse-number option value)]
    (when (neg? number)
      (throw (ex-info (str option " requires a non-negative number")
                      {:code :invalid-option-value :option option :value value})))
    number))

(defn- parse-class-threshold [option value]
  (let [[class-id threshold extra] (str/split value #"=" 3)]
    (when (or (str/blank? class-id) (str/blank? threshold) extra)
      (throw (ex-info (str option " requires CLASS=NUMBER")
                      {:code :invalid-option-value :option option :value value})))
    {:class (str/replace class-id #"^:" "")
     :value (parse-non-negative-number option threshold)}))

(defn parse-cli
  "Parse runner arguments into an options map."
  [args]
  (loop [remaining (seq args)
         options {:format :json :view :summary
                  :max-response-times [] :min-throughputs []}]
    (if-let [arg (first remaining)]
      (let [next-value (second remaining)]
        (case arg
          ("-h" "--help") (recur (next remaining) (assoc options :help true))
          ("-m" "--model")
          (if next-value
            (recur (nnext remaining) (assoc options :model-path next-value))
            (throw (ex-info "--model requires a path or -"
                            {:code :missing-option-value :option "--model"})))
          "--validate" (recur (next remaining) (assoc options :validate true))
          "--format"
          (if (#{"json" "edn"} next-value)
            (recur (nnext remaining) (assoc options :format (keyword next-value)))
            (throw (ex-info "--format must be json or edn"
                            {:code :invalid-option-value :option "--format"
                             :value next-value})))
          "--view"
          (if (#{"summary" "full"} next-value)
            (recur (nnext remaining) (assoc options :view (keyword next-value)))
            (throw (ex-info "--view must be summary or full"
                            {:code :invalid-option-value :option "--view"
                             :value next-value})))
          "--template"
          (if (contains? templates next-value)
            (recur (nnext remaining) (assoc options :template next-value))
            (throw (ex-info "--template must be open, closed, mixed, or msc"
                            {:code :invalid-option-value :option "--template"
                             :value next-value})))
          "--require-stable" (recur (next remaining) (assoc options :require-stable true))
          "--require-exact" (recur (next remaining) (assoc options :require-exact true))
          "--max-utilization-per-server"
          (if next-value
            (recur (nnext remaining)
                   (assoc options :max-utilization-per-server
                          (parse-non-negative-number arg next-value)))
            (throw (ex-info "--max-utilization-per-server requires a number"
                            {:code :missing-option-value :option arg})))
          "--max-response-time"
          (if next-value
            (recur (nnext remaining)
                   (update options :max-response-times conj
                           (parse-class-threshold arg next-value)))
            (throw (ex-info "--max-response-time requires CLASS=NUMBER"
                            {:code :missing-option-value :option arg})))
          "--min-throughput"
          (if next-value
            (recur (nnext remaining)
                   (update options :min-throughputs conj
                           (parse-class-threshold arg next-value)))
            (throw (ex-info "--min-throughput requires CLASS=NUMBER"
                            {:code :missing-option-value :option arg})))
          (throw (ex-info (str "Unknown option: " arg)
                          {:code :unknown-option :option arg}))))
      options)))

(defn- identifier [value]
  (cond
    (keyword? value) (if-let [ns (namespace value)]
                       (str ns "/" (name value))
                       (name value))
    (symbol? value) (str value)
    :else (str value)))

(defn- finite-number [value]
  (when (and (number? value) (Double/isFinite (double value)))
    (double value)))

(defn- class-result [class solved]
  (cond-> {:type (identifier (:type class))
           :throughput (finite-number (:throughput solved))
           :responseTime (finite-number (:response-time solved))
           :queueLength (finite-number (:queue-length solved))}
    (contains? class :response-time-sla)
    (assoc :responseTimeSla (double (:response-time-sla class))
           :slaMet (and (number? (:response-time solved))
                        (<= (:response-time solved) (:response-time-sla class))))))

(defn- class-node-result [solved]
  {:serviceDemand (finite-number (:service-demand solved))
   :residenceTime (finite-number (:residence-time solved))
   :queueLength (finite-number (:queue-length solved))
   :utilization (finite-number (:utilization solved))})

(defn- node-result [node]
  (cond-> {:kind (identifier (:kind node))
           :servers (:servers node)
           :residenceTime (finite-number (:residence-time node))
           :queueLength (finite-number (:queue-length node))
           :utilization (finite-number (:utilization node))
           :utilizationPerServer (finite-number (:utilization-per-server node))
           :saturated (boolean (:saturated? node))
           :classes (into (sorted-map)
                          (for [[class-id result] (:classes node)]
                            [(identifier class-id) (class-node-result result)]))}
    (contains? node :arrival-rate)
    (assoc :arrivalRate (finite-number (:arrival-rate node)))))

(defn- model-workloads [model]
  (if (= :layered (:model/type model)) (:workloads model) (:classes model)))

(defn- bottleneck [solution]
  (let [nodes (concat (vals (:nodes solution)) (vals (:tasks solution)))
        queue-nodes (filter #(not= :delay (:kind %)) nodes)
        candidates (if (seq queue-nodes) queue-nodes nodes)
        node (when (seq candidates)
               (apply max-key #(double (or (:utilization-per-server %) 0.0)) candidates))]
    (when node
      {:resource (identifier (:id node))
       :utilization (finite-number (:utilization node))
       :utilizationPerServer (finite-number (:utilization-per-server node))})))

(defn- warning [code message & fields]
  (merge {:code code :message message} (apply hash-map fields)))

(defn- solution-warnings [model solution validation-warnings]
  (let [node-warnings
        (mapcat
         (fn [[resource-id node]]
           (let [utilization (:utilization-per-server node)
                 queue? (not= :delay (:kind node))]
             (concat
              (when (and queue? (or (:saturated? node)
                                    (and (number? utilization) (>= utilization 1.0))))
                [(warning :saturated-resource
                          "Resource is saturated; queueing metrics may be unbounded"
                          :resource (identifier resource-id)
                          :utilizationPerServer (finite-number utilization))])
              (when (and queue? (number? utilization)
                         (<= 0.8 utilization) (< utilization 1.0))
                [(warning :high-utilization
                          "Resource utilization per server is at least 0.8"
                          :resource (identifier resource-id)
                          :utilizationPerServer (finite-number utilization))]))))
         (merge (:nodes solution) (:tasks solution)))
        class-warnings
        (mapcat
         (fn [class]
           (let [class-id (:id class)
                 solved (get-in solution [:classes class-id])
                 throughput (:throughput solved)
                 response (:response-time solved)
                 sla (:response-time-sla class)]
             (concat
              (when (and (number? throughput) (zero? throughput))
                [(warning :zero-throughput
                          "Class has zero throughput"
                          :class (identifier class-id))])
              (when (and sla (number? response) (> response sla))
                [(warning :response-time-sla-missed
                          "Class response time exceeds :response-time-sla"
                          :class (identifier class-id)
                          :responseTime (finite-number response)
                          :responseTimeSla (double sla))]))))
         (model-workloads model))]
    (vec
     (concat
      validation-warnings
      (when (:approximate? solution)
        [(warning :approximate-solver
                  "Selected solver is approximate"
                  :method (identifier (:method solution)))])
      (when (and (contains? solution :converged?) (not (:converged? solution)))
        [(warning :solver-did-not-converge
                  "Layered fixed-point solver reached its iteration limit"
                  :iterations (:iterations solution)
                  :maxRelativeError (finite-number (:max-relative-error solution)))])
      (when-not (:stable? solution)
        [(warning :unstable-model
                  "Offered workload reaches or exceeds queue capacity")])
      node-warnings
      class-warnings))))

(defn- class-by-name [model class-name]
  (some #(when (= class-name (identifier (:id %))) %) (model-workloads model)))

(defn- evaluate-checks [model solution options]
  (let [failures
        (vec
         (concat
          (when (and (:require-stable options) (not (:stable? solution)))
            [(warning :stability-required "Model is unstable")])
          (when (and (:require-exact options) (:approximate? solution))
            [(warning :exact-solver-required
                      "Selected solver is approximate"
                      :method (identifier (:method solution)))])
          (when-let [limit (:max-utilization-per-server options)]
            (for [[resource-id node] (merge (:nodes solution) (:tasks solution))
                  :let [actual (:utilization-per-server node)]
                  :when (and (not= :delay (:kind node))
                             (number? actual) (> actual limit))]
              (warning :max-utilization-exceeded
                       "Resource exceeds maximum utilization per server"
                       :resource (identifier resource-id)
                       :actual (finite-number actual) :limit limit)))
          (for [{class-name :class limit :value} (:max-response-times options)
                :let [class (class-by-name model class-name)
                      actual (when class
                               (get-in solution [:classes (:id class) :response-time]))]
                :when (or (nil? class) (not (number? actual)) (> actual limit))]
            (if class
              (warning :max-response-time-exceeded
                       "Class exceeds maximum response time"
                       :class class-name :actual (finite-number actual) :limit limit)
              (warning :unknown-class
                       "Evaluation predicate names an unknown class"
                       :class class-name)))
          (for [{class-name :class limit :value} (:min-throughputs options)
                :let [class (class-by-name model class-name)
                      actual (when class
                               (get-in solution [:classes (:id class) :throughput]))]
                :when (or (nil? class) (not (number? actual)) (< actual limit))]
            (if class
              (warning :min-throughput-not-met
                       "Class is below minimum throughput"
                       :class class-name :actual (finite-number actual) :limit limit)
              (warning :unknown-class
                       "Evaluation predicate names an unknown class"
                       :class class-name)))))]
    {:passed (empty? failures) :failures failures}))

(defn- entry-result [entry]
  {:task (identifier (:task entry))
   :throughput (finite-number (:throughput entry))
   :responseTime (finite-number (:response-time entry))
   :holdingTime (finite-number (:holding-time entry))})

(defn solution-view
  "Project a model and solution into the stable machine-output contract."
  ([model solution view] (solution-view model solution view [] {:passed true :failures []}))
  ([model solution view warnings checks]
  (cond-> {:schemaVersion (:plimsoll/schema-version model)
           :valid true
           :model (identifier (:id model))
           :method (identifier (:method solution))
           :stable (boolean (:stable? solution))
           :approximate (boolean (:approximate? solution))
           :bottleneck (bottleneck solution)
           :classes (into (sorted-map)
                          (for [class (model-workloads model)]
                            [(identifier (:id class))
                             (class-result class
                                           (get-in solution [:classes (:id class)]))]))
           :warnings warnings
           :checks checks}
    (contains? solution :converged?)
    (assoc :convergence {:converged (boolean (:converged? solution))
                         :iterations (:iterations solution)
                         :maxRelativeError (finite-number (:max-relative-error solution))})
    (= view :full)
    (assoc :nodes (into (sorted-map)
                        (for [[resource-id node] (:nodes solution)]
                          [(identifier resource-id) (node-result node)])))
    (and (= view :full) (:tasks solution))
    (assoc :tasks (into (sorted-map)
                        (for [[task-id task] (:tasks solution)]
                          [(identifier task-id) (node-result task)])))
    (and (= view :full) (:entries solution))
    (assoc :entries (into (sorted-map)
                          (for [[entry-id entry] (:entries solution)]
                            [(identifier entry-id) (entry-result entry)]))))))

(defn solve-model
  "Validate and solve an in-memory supported model.

  Returns the same data contract as the CLI without serializing it. An unstable
  model is a successful solve result. Invalid models are returned with
  `:valid false` and are not solved."
  ([model-value] (solve-model model-value {}))
  ([model-value {:keys [view] :or {view :summary} :as options}]
   (let [prepared (model/prepare-model model-value)]
     (if-not (:valid? prepared)
       {:schemaVersion (or (:plimsoll/schema-version model-value) model/schema-version)
        :valid false
        :errors (vec (:errors prepared))
        :warnings (vec (:warnings prepared))}
       (try
         (let [normalized (:model prepared)
               solution (pdq/solve normalized)
               checks (evaluate-checks normalized solution options)
               warnings (solution-warnings normalized solution
                                           (:warnings prepared))]
           (solution-view normalized solution view warnings checks))
         (catch Exception error
           {:schemaVersion (or (:plimsoll/schema-version model-value) model/schema-version)
            :valid true
            :solved false
            :errors [{:path [] :code :solver-error
                      :message (.getMessage error)}]}))))))

(defn- render [format value]
  (case format
    :json (json/encode value)
    :edn (pr-str value)))

(defn- requested-format [args]
  (if (some #(= ["--format" "edn"] %) (partition 2 1 args)) :edn :json))

(defn- validation-output [result]
  {:schemaVersion (or (get-in result [:model :plimsoll/schema-version]) model/schema-version)
   :valid (boolean (:valid? result))
   :model (some-> result :model :id identifier)
   :errors (vec (:errors result))
   :warnings (vec (:warnings result))})

(defn- solve-result [model-value options validation-warnings format]
  (try
    (let [solution (pdq/solve model-value)
          warnings (solution-warnings model-value solution validation-warnings)
          checks (evaluate-checks model-value solution options)
          output (solution-view model-value solution (:view options) warnings checks)]
      {:exit-code (if (:passed checks) 0 4)
       :output (render format output)})
    (catch Exception error
      {:exit-code 3
       :output (render format
                       {:schemaVersion (:plimsoll/schema-version model-value)
                        :valid true
                        :solved false
                        :errors [{:path [] :code :solver-error
                                  :message (.getMessage error)}]})})))

(defn execute
  "Execute runner args without exiting. Returns {:exit-code :output}."
  ([args] (execute args *in*))
  ([args reader]
   (try
     (let [options (parse-cli args)
           format (:format options)]
       (cond
         (:help options) {:exit-code 0 :output usage}

         (:template options)
         {:exit-code 0 :output (render format (get templates (:template options)))}

         (nil? (:model-path options))
         (throw (ex-info "--model is required unless --template is used"
                         {:code :missing-model}))

         :else
         (let [result (model/read-model (:model-path options) reader)]
           (cond
             (not (:valid? result))
             {:exit-code 2 :output (render format (validation-output result))}

             (:validate options)
             {:exit-code 0 :output (render format (validation-output result))}

             :else
             (solve-result (:model result) options (:warnings result) format)))))
     (catch Exception error
       (let [data (ex-data error)
             format (requested-format args)
             output {:schemaVersion model/schema-version
                     :valid false
                     :errors [{:path []
                               :code (identifier (or (:code data) :invalid-input))
                               :message (.getMessage error)}]}]
         {:exit-code 2 :output (render format output)})))))

(defn -main [& args]
  (let [{:keys [exit-code output]} (execute args)]
    (println output)
    (when (pos? exit-code)
      (System/exit exit-code))))
