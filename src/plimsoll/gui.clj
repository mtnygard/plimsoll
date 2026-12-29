(ns plimsoll.gui
  "A dependency-free browser UI for inspecting and solving Plimsoll models."
  (:gen-class)
  (:require [plimsoll.core :as pdq]
            [plimsoll.json :as json]
            [plimsoll.model :as schema-model]
            [plimsoll.simulation :as simulation]
            [plimsoll.simulation-export :as simulation-export]
            [plimsoll.study :as study]
            [plimsoll.study-web :as study-web]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.string :as str])
  (:import [com.sun.net.httpserver HttpExchange HttpHandler HttpServer]
           [java.net InetSocketAddress]
           [java.nio.charset StandardCharsets]
           [java.util UUID]
           [java.util.concurrent Executors]))

(def ^:private usage
  (str "Plimsoll queueing-network GUI\n\n"
       "Usage:\n"
       "  java -jar plimsoll-standalone.jar [options]  (open the demo model)\n"
       "  java -jar plimsoll-standalone.jar --model MODEL.edn [options]\n"
       "  java -jar plimsoll-standalone.jar --study STUDY-DIR [options]\n"
       "  java -jar plimsoll-standalone.jar MODEL.edn [options]\n\n"
       "Options:\n"
       "  -m, --model PATH  Plain EDN model file (may be outside this project)\n"
       "      --study PATH  Local telemetry-discovery study directory\n"
       "  -p, --port PORT   HTTP port; default 8080, or 0 for an available port\n"
       "      --host HOST   Bind address; default 127.0.0.1\n"
       "  -h, --help        Show this help\n"))

(defn- parse-port [value]
  (let [port (try (parse-long value) (catch Exception _ nil))]
    (when-not (and port (<= 0 port 65535))
      (throw (ex-info "Port must be an integer from 0 through 65535"
                      {:value value})))
    port))

(defn parse-cli
  "Parse standalone GUI command-line arguments. Public for launcher tests."
  [args]
  (loop [remaining (seq args)
         options {:host "127.0.0.1" :port 8080}]
    (if-let [arg (first remaining)]
      (case arg
        ("-h" "--help") (recur (next remaining) (assoc options :help true))
        ("-m" "--model") (if-let [value (second remaining)]
                              (recur (nnext remaining) (assoc options :model-path value))
                              (throw (ex-info "--model requires a file path" {})))
        "--study" (if-let [value (second remaining)]
                    (recur (nnext remaining) (assoc options :study-path value))
                    (throw (ex-info "--study requires a directory path" {})))
        ("-p" "--port") (if-let [value (second remaining)]
                            (recur (nnext remaining) (assoc options :port (parse-port value)))
                            (throw (ex-info "--port requires a value" {})))
        "--host" (if-let [value (second remaining)]
                   (recur (nnext remaining) (assoc options :host value))
                   (throw (ex-info "--host requires a value" {})))
        (if (str/starts-with? arg "-")
          (throw (ex-info (str "Unknown option: " arg) {:option arg}))
          (if (:model-path options)
            (throw (ex-info (str "Unexpected argument: " arg) {:argument arg}))
            (recur (next remaining) (assoc options :model-path arg)))))
      (do
        (when (and (:model-path options) (:study-path options))
          (throw (ex-info "--model and --study are mutually exclusive" {})))
        options))))

(defn- require-field [value field description]
  (when-not (contains? value field)
    (throw (ex-info (str description " requires " field) {:value value :field field}))))

(defn normalize-model
  "Validate a data-only model and apply the canonical schema defaults."
  [value]
  (let [prepared (schema-model/prepare-model value)]
    (when-not (:valid? prepared)
      (throw (ex-info "Model does not conform to the Plimsoll schema"
                      {:errors (:errors prepared)})))
    (:model prepared)))

(defn read-model
  "Read a safe, data-only EDN model file from any filesystem location."
  [path]
  (try
    (with-open [reader (java.io.PushbackReader. (io/reader path))]
      (let [value (edn/read {:eof ::eof} reader)]
        (when (= value ::eof)
          (throw (ex-info "Model file is empty" {:path (str path)})))
        (normalize-model value)))
    (catch java.io.FileNotFoundException _
      (throw (ex-info (str "Model file not found: " path) {:path (str path)})))
    (catch Exception error
      (if (and (ex-data error) (:path (ex-data error)))
        (throw error)
        (throw (ex-info (str "Could not read model " path ": " (.getMessage error))
                        {:path (str path)} error))))))

(defn- identifier [x]
  (cond
    (keyword? x) (name x)
    (symbol? x) (name x)
    :else (str x)))

(defn- service-type [{:keys [id kind servers]}]
  (let [label (str/lower-case (identifier id))]
    (cond
      (= kind :delay) "delay"
      (= kind :msc) "cluster"
      (re-find #"cpu|processor|compute" label) "cpu"
      (re-find #"db|database|sql" label) "database"
      (re-find #"disk|storage|volume" label) "storage"
      (re-find #"net|http|gateway|router" label) "network"
      (> servers 1) "cluster"
      :else "service")))

(defn- finite-number [x]
  (when (and (number? x) (Double/isFinite (double x)))
    (double x)))

(defn- node-view [resource solved-node]
  {:id (identifier (:id resource))
   :label (identifier (:id resource))
   :kind (identifier (:kind resource))
   :serviceType (service-type resource)
   :servers (:servers resource)
   :saturated (boolean (:saturated? solved-node))
   :metrics (when solved-node
              {:utilization (finite-number (:utilization solved-node))
               :utilizationPerServer (finite-number (:utilization-per-server solved-node))
               :residenceTime (finite-number (:residence-time solved-node))
               :queueLength (finite-number (:queue-length solved-node))})})

(defn- task-node-view [task solved-task]
  {:id (identifier (:id task))
   :label (identifier (:id task))
   :kind "task"
   :serviceType "cluster"
   :servers (:multiplicity task)
   :saturated (boolean (:saturated? solved-task))
   :metrics (when solved-task
              {:utilization (finite-number (:utilization solved-task))
               :utilizationPerServer (finite-number (:utilization-per-server solved-task))
               :residenceTime (finite-number (:residence-time solved-task))
               :queueLength (finite-number (:queue-length solved-task))})})

(defn- demand-parameters [resource-id entry]
  {:resourceId (identifier resource-id)
   :visits (double (if (map? entry) (:visits entry 1.0) 1.0))
   :serviceTime (double (if (map? entry) (:service-time entry) entry))})

(defn- parameters-view [model]
  (let [workloads (if (= :layered (:model/type model)) (:workloads model) (:classes model))]
   {:resources (mapv (fn [resource]
                       {:id (identifier (:id resource))
                        :servers (:servers resource)})
                     (:resources model))
    :tasks (mapv (fn [task]
                   {:id (identifier (:id task)) :multiplicity (:multiplicity task)})
                 (:tasks model))
    :classes (mapv (fn [class]
                     (cond-> {:id (identifier (:id class))
                              :type (identifier (:type class))
                              :responseTimeSla (finite-number (:response-time-sla class))
                              :demands (if (:demands class)
                                         (mapv (fn [resource]
                                                 (demand-parameters
                                                  (:id resource)
                                                  (get-in class [:demands (:id resource)])))
                                               (filter #(contains? (:demands class) (:id %))
                                                       (:resources model)))
                                         [])}
                      (= :open (:type class))
                      (assoc :arrivalRate (double (:arrival-rate class)))

                      (= :closed (:type class))
                      (assoc :customers (:customers class)
                             :thinkTime (double (:think-time class 0.0)))))
                    workloads)}))

(defn- numeric-parameter! [label value predicate]
  (when-not (and (number? value) (Double/isFinite (double value)) (predicate value))
    (throw (ex-info (str label " is invalid") {:parameter label :value value})))
  value)

(defn apply-parameters
  "Apply editable numeric parameters while preserving model shape and identity."
  [model parameters]
  (when-not (map? parameters)
    (throw (ex-info "Solve parameters must be an EDN map" {})))
  (if (= :layered (:model/type model))
    (let [resource-inputs (into {} (map (juxt :id identity) (:resources parameters)))
          class-inputs (into {} (map (juxt :id identity) (:classes parameters)))
          resources
          (mapv (fn [resource]
                  (if-let [input (get resource-inputs (identifier (:id resource)))]
                    (assoc resource :servers
                           (long (numeric-parameter! "servers" (:servers input)
                                                     #(and (pos? %)
                                                           (== (double %)
                                                               (Math/floor (double %)))))))
                    resource))
                (:resources model))
          workloads
          (mapv (fn [workload]
                  (if-let [input (get class-inputs (identifier (:id workload)))]
                    (cond-> workload
                      (= :open (:type workload))
                      (assoc :arrival-rate
                             (double (numeric-parameter! "arrival rate"
                                                         (:arrivalRate input) #(>= % 0))))
                      (= :closed (:type workload))
                      (assoc :customers
                             (long (numeric-parameter! "customers" (:customers input)
                                                       #(and (>= % 0)
                                                             (== (double %)
                                                                 (Math/floor (double %))))))
                             :think-time
                             (double (numeric-parameter! "think time"
                                                         (:thinkTime input) #(>= % 0))))
                      (some? (:responseTimeSla input))
                      (assoc :response-time-sla
                             (double (numeric-parameter! "response time SLA"
                                                         (:responseTimeSla input) pos?)))
                      (nil? (:responseTimeSla input))
                      (dissoc :response-time-sla))
                    workload))
                (:workloads model))]
      (assoc model :resources resources :workloads workloads))
    (let [resource-inputs (into {} (map (juxt :id identity) (:resources parameters)))
        class-inputs (into {} (map (juxt :id identity) (:classes parameters)))
        resources
        (mapv (fn [resource]
                (if-let [input (get resource-inputs (identifier (:id resource)))]
                  (let [servers (numeric-parameter! "servers" (:servers input)
                                                    #(and (pos? %) (== (double %) (Math/floor (double %)))))]
                    (assoc resource :servers (long servers)))
                  resource))
              (:resources model))
        classes
        (mapv
         (fn [class]
           (if-let [input (get class-inputs (identifier (:id class)))]
             (let [updated
                   (cond-> class
                     (= :open (:type class))
                     (assoc :arrival-rate
                            (double (numeric-parameter! "arrival rate" (:arrivalRate input) #(>= % 0))))

                     (= :closed (:type class))
                     (assoc :customers
                            (long (numeric-parameter! "customers" (:customers input)
                                                      #(and (>= % 0) (== (double %) (Math/floor (double %))))))
                            :think-time
                            (double (numeric-parameter! "think time" (:thinkTime input) #(>= % 0)))))
                   updated (if (some? (:responseTimeSla input))
                             (assoc updated :response-time-sla
                                    (double (numeric-parameter! "response time SLA"
                                                                (:responseTimeSla input) pos?)))
                             (dissoc updated :response-time-sla))
                   demand-inputs (into {} (map (juxt :resourceId identity) (:demands input)))
                   demands
                   (into {}
                         (for [[resource-id entry] (:demands updated)
                               :let [demand-input (get demand-inputs (identifier resource-id))]]
                           (if demand-input
                             [resource-id
                              (assoc (if (map? entry) entry {})
                                     :visits (double (numeric-parameter! "visits" (:visits demand-input) #(>= % 0)))
                                     :service-time (double (numeric-parameter! "service time"
                                                                              (:serviceTime demand-input) #(>= % 0))))]
                             [resource-id entry])))]
               (assoc updated :demands demands))
             class))
         (:classes model))]
      (assoc model :resources resources :classes classes))))

(defn- class-view [class solved-class]
  (let [sla (finite-number (:response-time-sla class))
        response (:response-time solved-class)]
    {:id (identifier (:id class))
     :type (identifier (:type class))
     :throughput (finite-number (:throughput solved-class))
     :responseTime (finite-number response)
     :queueLength (finite-number (:queue-length solved-class))
     :responseTimeSla sla
     :slaMet (when (and solved-class sla (number? response))
               (<= (double response) sla))}))

(defn- workload-node-id [class]
  (str "__workload__" (identifier (:id class))))

(defn- participating-resource-ids [model class]
  (->> (:resources model)
       (keep #(when (contains? (:demands class) (:id %)) (:id %)))
       vec))

(defn- workload-entry [model class]
  (if (= :layered (:model/type model))
    (some (fn [task]
            (when (some #(= (:entry class) (:id %)) (:entries task))
              (:id task)))
          (:tasks model))
    (or (:entry class)
      (let [participating (participating-resource-ids model class)]
        (if (seq (:edges model))
          (let [participating? (set participating)
                relevant (filter (fn [edge]
                                   (and (participating? (:source edge))
                                        (participating? (:target edge))
                                        (or (nil? (or (:class-id edge) (:class edge)))
                                            (= (:id class) (or (:class-id edge) (:class edge))))))
                                 (:edges model))
                targets (set (map :target relevant))
                roots (remove targets participating)]
            (if (= 1 (count roots)) (first roots) (first participating)))
          (first participating))))))

(defn- workload-view [model class solved-class]
  (let [result (class-view class solved-class)]
    (cond-> (assoc result
                   :id (workload-node-id class)
                   :classId (identifier (:id class))
                   :label (identifier (:id class))
                   :workloadType (identifier (:type class))
                   :entry (some-> (workload-entry model class) identifier))
      (= :open (:type class))
      (assoc :arrivalRate (double (:arrival-rate class)))

      (= :closed (:type class))
      (assoc :customers (:customers class)
             :thinkTime (double (:think-time class 0.0))))))

(defn- workload-edges [model]
  (->> (if (= :layered (:model/type model)) (:workloads model) (:classes model))
       (keep (fn [class]
               (when-let [entry (workload-entry model class)]
                 {:id (str "workload-entry-" (identifier (:id class)))
                  :source (workload-node-id class)
                  :target (identifier entry)
                  :classId (identifier (:id class))
                  :label (if (= :open (:type class)) "arrivals" "population")
                  :closed false})))
       vec))

(defn- graph-edges [model]
  (cond
    (= :layered (:model/type model))
    (let [entry-task (into {}
                           (for [task (:tasks model) entry (:entries task)]
                             [(:id entry) (:id task)]))
          host-edges (for [task (:tasks model) :when (:host task)]
                       {:id (str "host-" (identifier (:id task)))
                        :source (identifier (:id task))
                        :target (identifier (:host task))
                        :label "executes on" :closed false})
          call-edges
          (for [task (:tasks model)
                entry (:entries task)
                activity (:activities entry)
                :let [call (:call activity)]
                :when call]
            {:id (str "call-" (identifier (:id task)) "-" (identifier (:id activity)))
             :source (identifier (:id task))
             :target (identifier (get entry-task (:destination call)))
             :label (identifier (:type call))
             :closed false})]
      (vec (concat host-edges call-edges)))

    (seq (:edges model))
    (mapv (fn [i edge]
            {:id (identifier (or (:id edge) (str "edge-" i)))
             :source (identifier (:source edge))
             :target (identifier (:target edge))
             :classId (some-> (or (:class-id edge) (:class edge)) identifier)
             :label (:label edge)
             :closed (boolean (:closed edge))})
          (range)
          (:edges model))

    :else
    (let [resources (:resources model)]
      (->> (:classes model)
           (mapcat
            (fn [class]
              (let [station-ids (->> resources
                                     (keep #(when (contains? (:demands class) (:id %))
                                              (identifier (:id %))))
                                     vec)
                    forward-pairs (map #(vector false %) (partition 2 1 station-ids))
                    return-pair (when (and (= :closed (:type class)) (> (count station-ids) 1))
                                  [[true [(peek station-ids) (first station-ids)]]])
                    pairs (concat forward-pairs return-pair)]
                (map-indexed
                 (fn [i [closed [source target]]]
                   {:id (str (identifier (:id class)) "-" i)
                    :source source
                    :target target
                    :classId (identifier (:id class))
                    :closed closed})
                 pairs))))
           vec))))

(defn graph-data
  "Return the stable, JSON-friendly graph projection for a model and optional solve."
  ([model] (graph-data model nil))
  ([model solution]
   (let [layered? (= :layered (:model/type model))
         workloads (if layered? (:workloads model) (:classes model))]
   {:model {:id (identifier (:id model))
            :type (identifier (:model/type model :queueing))
            :method (some-> (:method solution) identifier)
            :stable (when solution (boolean (:stable? solution)))
            :approximate (boolean (:approximate? solution))
            :converged (when (contains? solution :converged?)
                         (boolean (:converged? solution)))
            :iterations (:iterations solution)}
    :simulation {:duration (:duration model 60.0)
                 :samplePeriod (:sample-period model 1.0)
                 :warmUp (:warm-up model 0.0)
                 :seed (:seed model)
                 :startTime (:start-time model)
                 :displayTimeZone (:display-time-zone model)
                 :timeUnit (name (:time-unit model :seconds))}
    :nodes (vec (concat
                 (map #(node-view % (get-in solution [:nodes (:id %)]))
                      (:resources model))
                 (when layered?
                   (map #(task-node-view % (get-in solution [:tasks (:id %)]))
                        (:tasks model)))))
    :workloads (mapv #(workload-view model % (get-in solution [:classes (:id %)]))
                     workloads)
    :edges (into (workload-edges model) (graph-edges model))
    :classes (mapv #(class-view % (get-in solution [:classes (:id %)]))
                   workloads)
    :parameters (parameters-view model)})))

(declare encode-json)

(defn- escape-json [s]
  (str/escape (str s) {\" "\\\"" \\ "\\\\" \backspace "\\b"
                       \formfeed "\\f" \newline "\\n" \return "\\r"
                       \tab "\\t"}))

(defn- encode-json [value]
  (cond
    (nil? value) "null"
    (string? value) (str "\"" (escape-json value) "\"")
    (keyword? value) (encode-json (name value))
    (boolean? value) (str value)
    (number? value) (if (Double/isFinite (double value)) (str value) "null")
    (map? value) (str "{" (str/join "," (map (fn [[k v]]
                                                  (str (encode-json (identifier k)) ":" (encode-json v)))
                                                value)) "}")
    (sequential? value) (str "[" (str/join "," (map encode-json value)) "]")
    :else (encode-json (str value))))

(def ^:private content-types
  {"/" "text/html; charset=utf-8"
   "/base.css" "text/css; charset=utf-8"
   "/plimsoll.svg" "image/svg+xml"
   "/app.js" "text/javascript; charset=utf-8"
   "/styles.css" "text/css; charset=utf-8"})

(def ^:private assets
  {"/" "public/index.html"
   "/base.css" "public/base.css"
   "/plimsoll.svg" "public/plimsoll.svg"
   "/app.js" "public/app.js"
   "/styles.css" "public/styles.css"})

(defn- utf8-bytes [body]
  (.getBytes (str body) StandardCharsets/UTF_8))

(defn- respond! [^HttpExchange exchange status content-type body]
  (let [payload (utf8-bytes body)]
    (.set (.getResponseHeaders exchange) "Content-Type" content-type)
    (.set (.getResponseHeaders exchange) "Cache-Control" "no-store")
    (.sendResponseHeaders exchange status (alength payload))
    (with-open [stream (.getResponseBody exchange)]
      (.write stream payload))))

(defn- asset-body [path]
  (some-> (get assets path) io/resource slurp))

(defn- request-edn [^HttpExchange exchange]
  (let [body (slurp (.getRequestBody exchange) :encoding "UTF-8")]
    (when-not (str/blank? body)
      (edn/read-string body))))

(defn- simulation-options [input]
  (cond-> {}
    (contains? input :duration) (assoc :duration (:duration input))
    (contains? input :samplePeriod) (assoc :sample-period (:samplePeriod input))
    (contains? input :sample-period) (assoc :sample-period (:sample-period input))
    (contains? input :warmUp) (assoc :warm-up (:warmUp input))
    (contains? input :warm-up) (assoc :warm-up (:warm-up input))
    (contains? input :startTime) (assoc :start-time (:startTime input))
    (contains? input :start-time) (assoc :start-time (:start-time input))
    (contains? input :displayTimeZone) (assoc :display-time-zone (:displayTimeZone input))
    (contains? input :display-time-zone) (assoc :display-time-zone (:display-time-zone input))
    (contains? input :timeUnit) (assoc :time-unit (some-> (:timeUnit input) keyword))
    (contains? input :time-unit) (assoc :time-unit (some-> (:time-unit input) keyword))
    (contains? input :seed) (assoc :seed (not-empty (:seed input)))))

(defn- active-job? [job]
  (= :running (:status job)))

(defn- download! [exchange filename text]
  (.set (.getResponseHeaders exchange) "Content-Disposition"
        (str "attachment; filename=\"" filename "\""))
  (respond! exchange 200 "application/edn; charset=utf-8" text))

(defn- uploaded-model [exchange]
  ;; Only the request body is input. Never interpret a client filename as a path.
  (with-open [reader (io/reader (.getRequestBody exchange) :encoding "UTF-8")]
    (let [{:keys [valid? model errors]} (schema-model/read-model "-" reader)]
      (when-not valid?
        (throw (ex-info "Could not open model" {:errors errors})))
      model)))

(defn- download-model! [exchange model {:keys [parameters simulation]}]
  ;; Apply draft edits to a copy, without solving or changing the running model.
  (let [draft (if parameters (apply-parameters model parameters) model)
        edited (reduce-kv (fn [m k v] (if (nil? v) (dissoc m k) (assoc m k v)))
                          draft (simulation-options simulation))
        text (binding [*print-namespace-maps* false *print-length* nil *print-level* nil]
               (with-out-str (pprint/pprint edited)))
        {:keys [valid? errors]} (schema-model/read-model "-" (java.io.StringReader. text))
        filename (str/replace (identifier (:id edited)) #"[^A-Za-z0-9_-]+" "-")]
    (when-not valid?
      (throw (ex-info "Could not export model" {:errors errors})))
    (download! exchange (str (if (str/blank? filename) "model" filename) ".edn") text)))

(defn- model-view [{:keys [model solution revision]}]
  (encode-json (assoc (graph-data model solution) :revision revision)))

(defn- require-current! [workbench snapshot]
  (when-not (identical? @workbench snapshot)
    (throw (ex-info "The model changed. Reload the page and try again." {:status 409}))))

(defn- job-wire [job]
  (cond-> {:id (:id job)
           :status (some-> (:status job) name)
           :progress (:progress job)
           :error (:error job)}
    (:result job) (assoc :result (simulation-export/wire-result (:result job)))))

(defn- handler [workbench simulation-job simulation-executor]
  (reify HttpHandler
    (handle [_ exchange]
      (let [path (.getPath (.getRequestURI exchange))
            method (.getRequestMethod exchange)
            {:keys [model revision] :as snapshot} @workbench
            expected (.getFirst (.getRequestHeaders exchange) "X-Plimsoll-Revision")]
        (try
          (cond
            (and expected (not= expected revision))
            (respond! exchange 409 "application/json; charset=utf-8"
                      (encode-json {:error "The model changed. Reload the page and try again."}))

            (and (= method "GET") (= path "/api/model"))
            (respond! exchange 200 "application/json; charset=utf-8" (model-view snapshot))

            (and (= method "GET") (= path "/api/starter.edn"))
            (download! exchange "plimsoll-starter.edn" (slurp (io/resource "public/starter.edn") :encoding "UTF-8"))

            (and (#{"GET" "POST"} method) (= path "/api/model.edn"))
            (download-model! exchange model (when (= method "POST") (request-edn exchange)))

            (and (= method "PUT") (= path "/api/model"))
            (let [replacement {:model (uploaded-model exchange) :revision (str (random-uuid))}
                  body (model-view replacement)]
              (locking workbench
                (require-current! workbench snapshot)
                (when (active-job? @simulation-job)
                  (throw (ex-info "Finish or cancel the simulation before uploading a model." {:status 409})))
                (reset! simulation-job nil)
                (reset! workbench replacement))
              (respond! exchange 200 "application/json; charset=utf-8" body))

            (and (= method "POST") (= path "/api/solve"))
            (let [parameters (request-edn exchange)
                  model (if parameters (apply-parameters model parameters) model)
                  solved {:model model :solution (pdq/solve model) :revision (str (random-uuid))}
                  body (model-view solved)]
              (locking workbench
                (require-current! workbench snapshot)
                (reset! workbench solved))
              (respond! exchange 200 "application/json; charset=utf-8" body))

            (and (= method "POST") (= path "/api/simulations"))
            (let [input (or (request-edn exchange) {})
                  options (simulation-options input)
                  id (str (UUID/randomUUID))
                  cancelled (atom false)
                  previous-result (:result @simulation-job)
                  initial {:id id :status :running :progress 0.0 :cancelled cancelled
                           :previous-result previous-result}]
              (locking workbench
                (require-current! workbench snapshot)
                (when (active-job? @simulation-job)
                  (throw (ex-info "A simulation is already running" {:status 409})))
                (reset! simulation-job initial))
              (.submit simulation-executor
                       ^Runnable
                       (fn []
                         (try
                           (let [result
                                 (simulation/simulate
                                  model
                                  (assoc options
                                         :cancelled? #(boolean @cancelled)
                                         :progress #(swap! simulation-job assoc
                                                           :progress (:fraction %))))]
                             (swap! simulation-job assoc :status :complete
                                    :progress 1.0 :result result))
                           (catch clojure.lang.ExceptionInfo error
                             (swap! simulation-job assoc
                                    :status (if (= :cancelled (:code (ex-data error)))
                                              :cancelled :failed)
                                    :result (:previous-result @simulation-job)
                                    :error (.getMessage error)))
                           (catch Exception error
                             (swap! simulation-job assoc :status :failed
                                    :result (:previous-result @simulation-job)
                                    :error (.getMessage error))))))
              (respond! exchange 202 "application/json; charset=utf-8"
                        (encode-json (job-wire @simulation-job))))

            (and (= method "GET") (str/starts-with? path "/api/simulations/"))
            (let [id (subs path (count "/api/simulations/"))
                  job @simulation-job]
              (if (= id (:id job))
                (respond! exchange 200 "application/json; charset=utf-8"
                          (encode-json (job-wire job)))
                (respond! exchange 404 "application/json; charset=utf-8"
                          (encode-json {:error "Simulation not found"}))))

            (and (= method "DELETE") (str/starts-with? path "/api/simulations/"))
            (let [id (subs path (count "/api/simulations/"))
                  job @simulation-job]
              (if (and (= id (:id job)) (active-job? job))
                (do (reset! (:cancelled job) true)
                    (respond! exchange 202 "application/json; charset=utf-8"
                              (encode-json {:id id :status "cancelling"})))
                (respond! exchange 404 "application/json; charset=utf-8"
                          (encode-json {:error "Active simulation not found"}))))

            (and (= method "GET") (contains? assets path))
            (respond! exchange 200 (get content-types path) (asset-body path))

            :else
            (respond! exchange 404 "application/json; charset=utf-8"
                      (encode-json {:error "Not found"})))
          (catch clojure.lang.ExceptionInfo error
            (respond! exchange (:status (ex-data error) 400) "application/json; charset=utf-8"
                      (encode-json (cond-> {:error (.getMessage error)}
                                     (:errors (ex-data error)) (assoc :errors (:errors (ex-data error)))))))
          (catch Exception error
            (respond! exchange 500 "application/json; charset=utf-8"
                      (encode-json {:error (.getMessage error)}))))))))

(defn start!
  "Serve a browser UI for model. Returns {:server :port :url :stop}."
  ([model] (start! model {}))
  ([model {:keys [host port] :or {host "127.0.0.1" port 8080}}]
   (let [server (HttpServer/create (InetSocketAddress. host (int port)) 0)
         workbench (atom {:model model :revision (str (random-uuid))})
         simulation-job (atom nil)
         executor (Executors/newCachedThreadPool)
         simulation-executor (Executors/newSingleThreadExecutor)]
     (.createContext server "/" (handler workbench simulation-job simulation-executor))
     (.setExecutor server executor)
     (.start server)
     (let [actual-port (.getPort (.getAddress server))]
       {:server server
        :port actual-port
        :url (str "http://" host ":" actual-port)
        :stop #(do (.stop server 0)
                   (when-let [cancelled (:cancelled @simulation-job)] (reset! cancelled true))
                   (.shutdownNow simulation-executor)
                   (.shutdownNow executor))}))))

(defn- loopback-host? [host]
  (or (= host "localhost")
      (= host "::1")
      (= host "0:0:0:0:0:0:0:1")
      (boolean (re-matches #"127(?:\.\d{1,3}){3}" host))))

(defn- request-headers [^HttpExchange exchange]
  (into {}
        (for [[key values] (.entrySet (.getRequestHeaders exchange))]
          [(str/lower-case (str key)) (first values)])))

(defn- study-asset [path token]
  (let [resource (case path
                   ("/base.css" "/plimsoll.svg") (get assets path)
                   "/" "public/study.html"
                   "/study.js" "public/study.js"
                   "/study.css" "public/study.css"
                   nil)]
    (when resource
      (cond-> (slurp (io/resource resource))
        (= path "/") (str/replace "__STUDY_TOKEN__" token)))))

(defn- study-handler [root token]
  (reify HttpHandler
    (handle [_ exchange]
      (let [path (.getPath (.getRequestURI exchange))
            method (.getRequestMethod exchange)]
        (if-let [asset (and (= method "GET") (study-asset path token))]
          (respond! exchange 200
                    (case path
                      ("/" "/base.css" "/plimsoll.svg") (get content-types path)
                      "/study.js" "text/javascript; charset=utf-8"
                      "/study.css" "text/css; charset=utf-8")
                    asset)
          (let [body (when-not (= method "GET")
                       (slurp (.getRequestBody exchange) :encoding "UTF-8"))
                response
                (study-web/handle root token
                                  {:method (keyword (str/lower-case method))
                                   :path path
                                   :headers (request-headers exchange)
                                   :body body})]
            (respond! exchange (:status response) (:content-type response)
                      (json/encode (:body response)))))))))

(defn start-study!
  "Serve the local analyst review UI for a study. Study mode is loopback-only."
  ([root] (start-study! root {}))
  ([root {:keys [host port] :or {host "127.0.0.1" port 8080}}]
   (when-not (loopback-host? host)
     (throw (ex-info "Study mode may bind only to a loopback host"
                     {:code :non-loopback-study-host :host host})))
   (study/read-manifest root)
   (let [server (HttpServer/create (InetSocketAddress. host (int port)) 0)
         executor (Executors/newCachedThreadPool)
         token (str/replace (str (UUID/randomUUID)) "-" "")]
     (.createContext server "/" (study-handler root token))
     (.setExecutor server executor)
     (.start server)
     (let [actual-port (.getPort (.getAddress server))]
       {:server server
        :port actual-port
        :url (str "http://" host ":" actual-port)
        :token token
        :stop #(do (.stop server 0) (.shutdownNow executor))}))))

(defn demo-model []
  (pdq/model
   :checkout-platform
   [(pdq/resource :api-gateway)
    (pdq/resource :application {:servers 4})
    (pdq/resource :database)
    (pdq/resource :network {:kind :delay})]
   [(pdq/open-class :requests 35.0
                    {:api-gateway 0.002
                     :application {:visits 2.0 :service-time 0.004}
                     :database {:visits 0.4 :service-time 0.012}
                     :network 0.002})]))

(defn -main [& args]
  (try
    (let [{:keys [model-path study-path host port help]} (parse-cli args)]
      (if help
        (println usage)
        (if study-path
          (let [{:keys [url stop]} (start-study! study-path
                                                 {:host host :port port})]
            (println (str "Loaded study "
                          (:id (study/read-manifest study-path))
                          " from " (.getAbsolutePath (io/file study-path))))
            (println (str "Plimsoll study review is running at " url))
            (.addShutdownHook (Runtime/getRuntime) (Thread. stop)))
          (let [model (if model-path (read-model model-path) (demo-model))
                {:keys [url stop]} (start! model {:host host :port port})]
            (println (str "Loaded model " (identifier (:id model))
                          (when model-path
                            (str " from " (.getAbsolutePath (io/file model-path))))))
            (println (str "Plimsoll GUI is running at " url))
            (.addShutdownHook (Runtime/getRuntime) (Thread. stop))))))
    (catch Exception error
      (binding [*out* *err*]
        (println (str "Error: " (.getMessage error)))
        (println)
        (println usage))
      (System/exit 1))))
