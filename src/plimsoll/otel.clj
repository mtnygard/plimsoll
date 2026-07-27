(ns plimsoll.otel
  "Bounded OTLP JSONL import and deterministic model discovery."
  (:require [plimsoll.json :as json]
            [plimsoll.study :as study]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io BufferedWriter PushbackReader]
           [java.nio.file Files LinkOption Path]
           [java.time Instant]))

(def mapping-schema-version 1)
(def ^:private partition-count 32)

(defn- read-one-edn [path]
  (with-open [reader (PushbackReader. (io/reader path))]
    (let [value (edn/read {:eof ::eof} reader)
          trailing (edn/read {:eof ::eof} reader)]
      (when (= value ::eof)
        (throw (ex-info "OTel mapping file is empty" {:code :empty-mapping})))
      (when-not (= trailing ::eof)
        (throw (ex-info "OTel mapping must contain one EDN value"
                        {:code :multiple-edn-values})))
      value)))

(defn- parse-instant [value field]
  (try
    (Instant/parse (str value))
    (catch Exception _
      (throw (ex-info (str field " must be an ISO-8601 instant")
                      {:code :invalid-window :field field :value value})))))

(defn validate-mapping [mapping]
  (let [start (get-in mapping [:window :start])
        end (get-in mapping [:window :end])
        errors
        (vec
         (concat
          (when-not (= mapping-schema-version
                       (:plimsoll.otel/schema-version mapping))
            [(study/issue [:plimsoll.otel/schema-version] :unsupported-mapping-schema
                          "OTel mapping schema version must be 1")])
          (when-not (map? (:window mapping))
            [(study/issue [:window] :missing-window
                          "OTel mapping requires an analysis window")])
          (when-not (map? (:metrics mapping))
            [(study/issue [:metrics] :missing-metric-mappings
                          "OTel mapping requires a :metrics map")])
          (try
            (when (and start end
                       (not (.isBefore (parse-instant start :start)
                                       (parse-instant end :end))))
              [(study/issue [:window] :invalid-window
                            "Analysis window start must precede end")])
            (catch Exception error
              [(study/issue [:window] :invalid-window (.getMessage error))]))))]
    {:valid? (empty? errors) :errors errors}))

(defn decode-any-value
  "Decode an OTLP AnyValue JSON object into a Clojure value."
  [value]
  (cond
    (nil? value) nil
    (contains? value "stringValue") (get value "stringValue")
    (contains? value "boolValue") (boolean (get value "boolValue"))
    (contains? value "intValue")
    (let [raw (get value "intValue")]
      (try (parse-long (str raw)) (catch Exception _ (bigint raw))))
    (contains? value "doubleValue") (double (get value "doubleValue"))
    (contains? value "bytesValue") (get value "bytesValue")
    (contains? value "arrayValue")
    (mapv decode-any-value (get-in value ["arrayValue" "values"] []))
    (contains? value "kvlistValue")
    (into {}
          (for [entry (get-in value ["kvlistValue" "values"] [])]
            [(get entry "key") (decode-any-value (get entry "value"))]))
    :else nil))

(defn- attributes [entries]
  (into {}
        (keep (fn [entry]
                (when-let [key (get entry "key")]
                  [key (decode-any-value (get entry "value"))])))
        (or entries [])))

(defn- parse-bigint [value]
  (when (some? value)
    (try (bigint value) (catch Exception _ nil))))

(defn- instant-nanos [value]
  (let [instant (parse-instant value :window)]
    (+ (*' (.getEpochSecond instant) 1000000000) (.getNano instant))))

(defn- span-kind [kind]
  (case kind
    1 :internal
    2 :server
    3 :client
    4 :producer
    5 :consumer
    "SPAN_KIND_INTERNAL" :internal
    "SPAN_KIND_SERVER" :server
    "SPAN_KIND_CLIENT" :client
    "SPAN_KIND_PRODUCER" :producer
    "SPAN_KIND_CONSUMER" :consumer
    :unspecified))

(defn trace-object-spans
  "Flatten one OTLP TracesData JSON object into compact span maps."
  [object mapping]
  (when-not (contains? object "resourceSpans")
    (throw (ex-info "Trace JSONL line must contain resourceSpans"
                    {:code :wrong-signal-type})))
  (let [service-key (get-in mapping [:identity :service] "service.name")
        instance-key (get-in mapping [:identity :instance] "service.instance.id")
        window-start (instant-nanos (get-in mapping [:window :start]))
        window-end (instant-nanos (get-in mapping [:window :end]))]
    (vec
     (for [resource-spans (get object "resourceSpans" [])
           :let [resource-attributes
                 (attributes (get-in resource-spans ["resource" "attributes"]))]
           scope-spans (or (get resource-spans "scopeSpans")
                           (get resource-spans "instrumentationLibrarySpans")
                           [])
           span (get scope-spans "spans" [])
           :let [span-attributes (attributes (get span "attributes"))
                 combined (merge resource-attributes span-attributes)
                 start-nanos (parse-bigint (get span "startTimeUnixNano"))
                 end-nanos (parse-bigint (get span "endTimeUnixNano"))]
           :when (and start-nanos end-nanos
                      (<= start-nanos window-end)
                      (>= end-nanos window-start))]
       {:trace-id (get span "traceId")
        :span-id (get span "spanId")
        :parent-span-id (not-empty (get span "parentSpanId"))
        :name (get span "name")
        :kind (span-kind (get span "kind"))
        :start-nanos start-nanos
        :end-nanos end-nanos
        :service (some-> (get resource-attributes service-key) str)
        :instance (some-> (get resource-attributes instance-key) str)
        :attributes combined
        :status (get-in span ["status" "code"])}))))

(defn- point-value [point]
  (cond
    (contains? point "asDouble") (double (get point "asDouble"))
    (contains? point "asInt") (double (bigint (get point "asInt")))
    (contains? point "count") (double (bigint (get point "count")))
    :else nil))

(defn metric-object-points
  "Flatten one OTLP MetricsData JSON object into metric point maps."
  [object]
  (when-not (contains? object "resourceMetrics")
    (throw (ex-info "Metric JSONL line must contain resourceMetrics"
                    {:code :wrong-signal-type})))
  (vec
   (for [resource-metrics (get object "resourceMetrics" [])
         :let [resource-attributes
               (attributes (get-in resource-metrics ["resource" "attributes"]))]
         scope-metrics (or (get resource-metrics "scopeMetrics")
                           (get resource-metrics "instrumentationLibraryMetrics")
                           [])
         metric (get scope-metrics "metrics" [])
         :let [[metric-type data]
               (some (fn [key]
                       (when-let [candidate (get metric key)]
                         [(keyword key) candidate]))
                     ["sum" "gauge" "histogram"])]
         point (get data "dataPoints" [])
         :let [value (point-value point)]
         :when (number? value)]
     {:name (get metric "name")
      :description (get metric "description")
      :unit (get metric "unit")
      :metric-type metric-type
      :temporality (get data "aggregationTemporality")
      :monotonic (boolean (get data "isMonotonic"))
      :start-nanos (parse-bigint (get point "startTimeUnixNano"))
      :time-nanos (parse-bigint (get point "timeUnixNano"))
      :value value
      :attributes (merge resource-attributes
                         (attributes (get point "attributes")))})))

(defn- selected-service? [mapping service]
  (let [included (set (map str (get-in mapping [:scope :include-services] [])))
        excluded (set (map str (get-in mapping [:scope :exclude-services] [])))]
    (and service
         (not (contains? excluded service))
         (or (empty? included) (contains? included service)))))

(defn- dependency-id [span]
  (let [attrs (:attributes span)]
    (or (get attrs "peer.service")
        (get attrs "server.address")
        (get attrs "db.system")
        (get attrs "messaging.system"))))

(defn- operation-name [mapping span]
  (let [attribute (get-in mapping [:workloads :operation-attribute])
        raw (or (and attribute (get-in span [:attributes attribute]))
                (:name span)
                "unnamed")]
    (-> (str raw)
        (str/replace #"\b[0-9a-fA-F]{8,}\b" "{id}")
        (str/replace #"/\d+(?=/|$)" "/{id}"))))

(defn- identifier [value]
  (let [slug (-> (str value)
                 str/lower-case
                 (str/replace #"[^a-z0-9._-]+" "-")
                 (str/replace #"(^-+|-+$)" ""))]
    (if (str/blank? slug) "unnamed" slug)))

(defn- descendant-span-ids [span-by-id root-id]
  (let [children (reduce (fn [result span]
                           (if-let [parent (:parent-span-id span)]
                             (update result parent (fnil conj []) (:span-id span))
                             result))
                         {} (vals span-by-id))]
    (loop [pending [root-id] seen #{}]
      (if-let [id (peek pending)]
        (if (seen id)
          (recur (pop pending) seen)
          (recur (into (pop pending) (get children id [])) (conj seen id)))
        seen))))

(defn- merge-trace [state spans mapping]
  (let [duplicates (atom [])
        span-by-id
        (reduce
         (fn [result span]
           (if-let [existing (get result (:span-id span))]
             (do
               (when-not (= existing span)
                 (swap! duplicates conj
                        {:code :conflicting-duplicate-span
                         :traceId (:trace-id span) :spanId (:span-id span)}))
               result)
             (assoc result (:span-id span) span)))
         {} spans)
        selected? #(selected-service? mapping (:service %))
        roots (filter #(and (= :server (:kind %))
                            (selected? %)
                            (let [parent (get span-by-id (:parent-span-id %))]
                              (or (nil? parent) (not (selected? parent)))))
                      (vals span-by-id))
        state (update state :diagnostics into @duplicates)
        state (update state :diagnostics into
                      (for [root roots
                            :when (and (:parent-span-id root)
                                       (nil? (get span-by-id
                                                  (:parent-span-id root))))]
                        {:code :missing-parent-span
                         :traceId (:trace-id root)
                         :spanId (:span-id root)}))
        state
        (reduce
         (fn [result span]
           (let [service (:service span)]
             (cond-> result
               (selected? span)
               (update-in [:resources service]
                          (fn [resource]
                            (-> (merge {:id service :instances #{}} resource)
                                (cond-> (:instance span)
                                  (update :instances conj (:instance span))))))

               (and (#{:client :producer} (:kind span))
                    (dependency-id span))
               (update-in [:dependencies (str (dependency-id span))]
                          #(merge {:id (str (dependency-id span))
                                   :external true
                                   :observations 0}
                                  (update (or % {}) :observations (fnil inc 0)))))))
         state (vals span-by-id))]
    (reduce
     (fn [result root]
       (let [ids (descendant-span-ids span-by-id (:span-id root))
             participating (filter selected? (keep span-by-id ids))
             station-spans (filter #(#{:server :consumer} (:kind %))
                                   participating)
             entry (:service root)
             operation (operation-name mapping root)
             workload-id (identifier (str entry "-" operation))
             visits (frequencies (keep :service station-spans))
             first-starts
             (reduce (fn [values span]
                       (if (and (:service span) (:start-nanos span)
                                (:start-nanos root))
                         (update values (:service span)
                                 (fnil min (:start-nanos span))
                                 (:start-nanos span))
                         values))
                     {} station-spans)
             offsets (into {}
                           (for [[service start] first-starts]
                             [service (double (/ (- start (:start-nanos root))
                                                 1000000000.0))]))
             edges
             (keep (fn [span]
                     (let [parent (get span-by-id (:parent-span-id span))]
                       (when (and parent
                                  (selected? parent)
                                  (selected? span)
                                  (not= (:service parent) (:service span)))
                         [(:service parent) (:service span)])))
                   participating)
             key [entry operation]]
         (-> result
             (update-in [:workloads key]
                        (fn [workload]
                          (-> (merge {:id workload-id
                                      :entry-service entry
                                      :operation operation
                                      :transactions 0
                                      :visit-totals {}
                                      :offsets {}}
                                     workload)
                              (update :transactions inc)
                              (update :visit-totals
                                      #(merge-with + (or % {}) visits))
                              (update :offsets
                                      #(merge-with into (or % {})
                                                   (into {}
                                                         (for [[service offset] offsets]
                                                           [service [offset]])))))))
             (update :edges
                     #(merge-with + (or % {}) (frequencies edges))))))
     state roots)))

(defn- delete-tree! [^Path root]
  (when (Files/exists root (make-array LinkOption 0))
    (with-open [paths (Files/walk root (make-array java.nio.file.FileVisitOption 0))]
      (doseq [path (reverse (vec (.toList paths)))]
        (Files/deleteIfExists path)))))

(defn- trace-discovery [study-root trace-path mapping]
  (let [temporary (Files/createTempDirectory
                   (study/resolve-path study-root "imports")
                   ".trace-work-"
                   (make-array java.nio.file.attribute.FileAttribute 0))
        writers (object-array partition-count)
        line-number (volatile! 0)
        diagnostics (atom [])]
    (try
      (with-open [reader (io/reader (.toFile ^Path trace-path)
                                    :encoding "UTF-8")]
        (doseq [line (line-seq reader)
                :when (not (str/blank? line))]
          (vswap! line-number inc)
          (try
            (let [object (json/decode line)
                  spans (trace-object-spans object mapping)]
              (doseq [span spans]
                (if (and (:trace-id span) (:span-id span))
                  (let [partition (mod (hash (:trace-id span)) partition-count)
                        path (.resolve temporary (format "part-%02d.edn" partition))
                        writer (or (aget writers partition)
                                   (let [created (io/writer (.toFile path)
                                                            :encoding "UTF-8")]
                                     (aset writers partition created)
                                     created))]
                    (.write ^BufferedWriter writer (pr-str span))
                    (.newLine ^BufferedWriter writer))
                  (swap! diagnostics conj
                         {:code :missing-span-identity :line @line-number}))))
            (catch Exception error
              (throw (ex-info (str "Invalid trace JSONL line " @line-number
                                   ": " (.getMessage error))
                              {:code (or (:code (ex-data error)) :invalid-trace-jsonl)
                               :line @line-number}
                              error))))))
      (doseq [writer writers :when writer] (.close ^java.io.Writer writer))
      (let [initial {:resources {} :dependencies {} :workloads {}
                     :edges {} :diagnostics @diagnostics}]
        (reduce
         (fn [state partition]
           (let [path (.resolve temporary (format "part-%02d.edn" partition))]
             (if-not (Files/isRegularFile path (make-array LinkOption 0))
               state
               (with-open [reader (io/reader (.toFile path))]
                 (let [groups (group-by :trace-id
                                        (map edn/read-string (line-seq reader)))]
                   (reduce (fn [result [_ spans]]
                             (merge-trace result spans mapping))
                           state groups))))))
         initial (range partition-count)))
      (finally
        (doseq [writer writers :when writer]
          (try (.close ^java.io.Writer writer) (catch Exception _)))
        (delete-tree! temporary)))))

(defn- metric-selector? [selector point]
  (and
   (or (= (:name selector) (:name point))
       (and (:name-pattern selector)
            (re-matches (re-pattern (:name-pattern selector)) (:name point))))
   (every? (fn [[key value]]
             (= (str value) (str (get-in point [:attributes (name key)]))))
           (:attributes selector))))

(defn- selectors [mapping role]
  (let [value (get-in mapping [:metrics role])]
    (cond (nil? value) []
          (vector? value) value
          :else [value])))

(defn- point-time-in-window? [point start-nanos end-nanos]
  (let [time (:time-nanos point)]
    (and time (<= start-nanos time end-nanos))))

(defn- selector-dimension [selector point dimension default]
  (or (get selector dimension)
      (when-let [attribute (get selector (keyword (str (name dimension) "-attribute")))]
        (get-in point [:attributes (name attribute)]))
      default))

(defn- counter-delta [points selector]
  (let [ordered (sort-by :time-nanos points)
        scale (double (or (:scale selector) 1.0))
        delta? (some #(#{1 "AGGREGATION_TEMPORALITY_DELTA"} (:temporality %))
                     ordered)
        values (map #(* scale (:value %)) ordered)]
    (cond
      (empty? values) nil
      delta? (reduce + 0.0 values)
      (= 1 (count values)) (first values)
      :else
      (reduce + 0.0
              (map (fn [[before after]]
                     (if (>= after before) (- after before) after))
                   (partition 2 1 values))))))

(defn- counter-reset-count [points]
  (let [ordered (sort-by :time-nanos points)]
    (count
     (filter (fn [[before after]]
               (< (:value after) (:value before)))
             (partition 2 1 ordered)))))

(defn- excessive-gap-count [points expected-period-seconds]
  (if-not (and expected-period-seconds (pos? expected-period-seconds))
    0
    (let [limit (* 2.0 expected-period-seconds 1000000000.0)
          ordered (sort-by :time-nanos points)]
      (count
       (filter (fn [[before after]]
                 (> (double (- (:time-nanos after)
                               (:time-nanos before)))
                    limit))
               (partition 2 1 ordered))))))

(defn- metric-discovery [metric-path mapping]
  (let [start (parse-instant (get-in mapping [:window :start]) :start)
        end (parse-instant (get-in mapping [:window :end]) :end)
        start-nanos (+ (*' (.getEpochSecond start) 1000000000)
                       (.getNano start))
        end-nanos (+ (*' (.getEpochSecond end) 1000000000) (.getNano end))
        duration-seconds
        (/ (double (.toNanos (java.time.Duration/between start end)))
           1000000000.0)
        points
        (with-open [reader (io/reader (.toFile ^Path metric-path)
                                      :encoding "UTF-8")]
          (vec
           (mapcat
            (fn [[index line]]
              (if (str/blank? line)
                []
                (try
                  (metric-object-points (json/decode line))
                  (catch Exception error
                    (throw (ex-info (str "Invalid metric JSONL line " (inc index)
                                         ": " (.getMessage error))
                                    {:code (or (:code (ex-data error))
                                               :invalid-metric-jsonl)
                                     :line (inc index)}
                                    error))))))
            (map-indexed vector (line-seq reader)))))
        points (filter #(point-time-in-window? % start-nanos end-nanos) points)
        role-series
        (fn [role dimensions]
          (for [selector (selectors mapping role)
                :let [matched (filter #(metric-selector? selector %) points)]
                :when (seq matched)]
            {:selector selector
             :groups
             (group-by
              (fn [point]
                (mapv #(selector-dimension selector point % nil) dimensions))
              matched)}))
        request-counts
        (into {}
              (for [{:keys [selector groups]} (role-series :request-count [:class])
                    [[class-id] group] groups
                    :when class-id]
                [(identifier class-id) (counter-delta group selector)]))
        busy-times
        (into {}
              (for [{:keys [selector groups]} (role-series :busy-time
                                                           [:class :resource])
                    [[class-id resource-id] group] groups
                    :when (and class-id resource-id)]
                [[(identifier class-id) (str resource-id)]
                 (counter-delta group selector)]))
        utilizations
        (into {}
              (for [{:keys [selector groups]} (role-series :utilization [:resource])
                    [[resource-id] group] groups
                    :when resource-id]
                [(str resource-id)
                 (* (double (or (:scale selector) 1.0))
                    (/ (reduce + (map :value group)) (count group)))]))
        capacities
        (into {}
              (for [{:keys [selector groups]} (role-series :capacity [:resource])
                    [[resource-id] group] groups
                    :when resource-id
                    :let [values (map #(* (double (or (:scale selector) 1.0))
                                          (:value %))
                                      group)
                          rounded (map #(long (Math/round (double %))) values)]]
                [(str resource-id)
                 {:constant? (= 1 (count (distinct rounded)))
                  :value (when (= 1 (count (distinct rounded))) (first rounded))
                  :min (apply min rounded)
                 :median (nth (vec (sort rounded)) (quot (count rounded) 2))
                  :max (apply max rounded)}]))
        diagnostics
        (vec
         (mapcat
          (fn [[role dimensions]]
            (mapcat
             (fn [selector]
               (let [matched (filter #(metric-selector? selector %) points)
                     missing-dimensions
                     (count
                      (filter
                       (fn [point]
                         (some #(nil? (selector-dimension
                                      selector point % nil))
                               dimensions))
                       matched))
                     delta? (some #(#{1 "AGGREGATION_TEMPORALITY_DELTA"}
                                      (:temporality %))
                                  matched)
                     resets (if (and (#{:request-count :busy-time} role)
                                     (not delta?))
                              (counter-reset-count matched) 0)
                     gaps (excessive-gap-count
                           matched (:expected-period-seconds selector))
                     units (set (remove str/blank? (map :unit matched)))]
                 (concat
                  (when (pos? missing-dimensions)
                    [{:code :metric-cardinality-loss
                      :role role :metric (:name selector)
                      :points missing-dimensions}])
                  (when (pos? resets)
                    [{:code :counter-reset
                      :role role :metric (:name selector)
                      :resets resets}])
                  (when (pos? gaps)
                    [{:code :metric-gaps
                      :role role :metric (:name selector)
                      :gaps gaps}])
                  (when (and (:source-unit selector)
                             (seq units)
                             (not= #{(:source-unit selector)} units))
                    [{:code :inconsistent-metric-unit
                      :role role :metric (:name selector)
                      :expected (:source-unit selector)
                      :observed (vec (sort units))}]))))
             (selectors mapping role)))
          [[:request-count [:class]]
           [:busy-time [:class :resource]]
           [:utilization [:resource]]
           [:capacity [:resource]]]))]
    {:window {:start (str start) :end (str end)
              :duration-seconds duration-seconds}
     :request-counts request-counts
     :busy-times busy-times
     :utilizations utilizations
     :capacities capacities
     :diagnostics diagnostics
     :point-count (count points)}))

(defn- median [values]
  (when (seq values)
    (let [ordered (vec (sort values))]
      (nth ordered (quot (count ordered) 2)))))

(defn- target [entity id field & [resource]]
  (cond-> {:entity entity :id id :field field}
    resource (assoc :resource resource)))

(defn- assemble [trace metrics source-ids mapping]
  (let [duration (get-in metrics [:window :duration-seconds])
        resources
        (vec
         (concat
          (for [[id resource] (sort-by key (:resources trace))
                :let [capacity (get-in metrics [:capacities id])]]
            {:id id
             :candidate-type :service
             :included nil
             :kind nil
             :servers (when (:constant? capacity) (:value capacity))
             :capacity capacity
             :observed {:utilization (get-in metrics [:utilizations id])}
             :instances (count (:instances resource))})
          (for [[id dependency] (sort-by key (:dependencies trace))
                :when (not (contains? (:resources trace) id))]
            (assoc dependency :candidate-type :dependency
                   :included nil :kind nil :servers nil))))
        workloads
        (vec
         (for [[_ workload] (sort-by (comp :id val) (:workloads trace))
               :let [transactions (:transactions workload)
                     visits (into {}
                                  (for [[resource total] (:visit-totals workload)]
                                    [resource (/ (double total) transactions)]))
                     route (->> (:offsets workload)
                                (sort-by (fn [[resource offsets]]
                                           [(median offsets) resource]))
                                (mapv first))
                     request-count (get-in metrics [:request-counts (:id workload)])
                     arrival (when (and request-count (pos? duration))
                               (/ request-count duration))
                     demands
                     (into {}
                           (for [[resource visit-count] visits
                                 :let [busy (get-in metrics
                                                    [:busy-times
                                                     [(:id workload) resource]])
                                       total-demand
                                       (or (when (and busy request-count
                                                      (pos? request-count))
                                             (/ busy request-count))
                                           (let [util (get-in metrics [:utilizations resource])
                                                 capacity (get-in metrics [:capacities resource])]
                                             (when (and (= 1 (count (:workloads trace)))
                                                        util (:constant? capacity)
                                                        request-count
                                                        (pos? request-count))
                                               (/ (* util (:value capacity) duration)
                                                  request-count))))
                                       service-time
                                       (when (and total-demand (pos? visit-count))
                                         (/ total-demand visit-count))]]
                             [resource {:visits visit-count
                                        :service-time service-time
                                        :service-demand total-demand}]))]]
           {:id (:id workload)
            :operation (:operation workload)
            :entry (:entry-service workload)
            :type :open
            :included nil
            :transactions transactions
            :arrival-rate arrival
            :route route
            :demands demands}))
        topology
        (vec (for [[[source destination] count] (sort-by key (:edges trace))]
               {:source source :target destination :observations count}))
        observations
        (vec
         (concat
          (for [resource resources]
            {:target (target :resource (:id resource) :identity)
             :state :measured
             :value (:id resource)
             :unit :identity
             :source source-ids
             :method :otel-resource-attribute})
          (for [resource resources]
            {:target (target :resource (:id resource) :servers)
             :state (if (:servers resource) :derived :missing)
             :value (:servers resource)
             :unit :servers
             :source source-ids
             :method (if (:servers resource)
                       :constant-capacity-metric :requires-analyst)})
          (for [resource resources
                :let [utilization (get-in resource [:observed :utilization])]
                :when (number? utilization)]
            {:target (target :resource (:id resource) :utilization)
             :state :derived
             :value utilization
             :unit :fraction
             :source source-ids
             :method :time-window-average})
          (mapcat
           (fn [workload]
             (concat
              [{:target (target :workload (:id workload) :arrival-rate)
                :state (if (:arrival-rate workload) :derived :missing)
                :value (:arrival-rate workload)
                :unit :per-second
                :source source-ids
                :method (if (:arrival-rate workload)
                          :completed-requests-per-window :requires-metric-mapping)}
               {:target (target :workload (:id workload) :route)
                :state :derived
                :value (:route workload)
                :unit :resource-ids
                :source source-ids
                :method :median-first-participation}]
              (mapcat
               (fn [[resource demand]]
                 [{:target (target :workload (:id workload) :visits resource)
                   :state :derived
                   :value (:visits demand)
                   :unit :visits-per-transaction
                   :source source-ids
                   :method :mean-spans-per-root}
                  {:target (target :workload (:id workload) :service-time resource)
                   :state (if (:service-time demand) :derived :missing)
                   :value (:service-time demand)
                   :unit :seconds
                   :source source-ids
                   :method (if (:service-time demand)
                             :busy-time-over-throughput-and-visits
                             :requires-class-attributable-busy-time)}])
               (:demands workload))))
           workloads)))
        unresolved
        (vec
         (concat
          (mapcat
           (fn [resource]
             (concat
              [(target :resource (:id resource) :included)
               (target :resource (:id resource) :kind)]
              (when-not (:servers resource)
                [(target :resource (:id resource) :servers)])))
           resources)
          (mapcat
           (fn [workload]
             (concat
              [(target :workload (:id workload) :included)
               (target :workload (:id workload) :type)
               (target :workload (:id workload) :route)]
              (when-not (:arrival-rate workload)
                [(target :workload (:id workload) :arrival-rate)])
              (mapcat (fn [[resource demand]]
                        (concat
                         [(target :workload (:id workload) :visits resource)]
                         (when-not (:service-time demand)
                           [(target :workload (:id workload)
                                    :service-time resource)])))
                      (:demands workload))))
           workloads)))]
    {:evidence {:plimsoll.evidence/schema-version 1
                :window (:window metrics)
                :observations observations
                :diagnostics (vec (concat (:diagnostics trace)
                                          (:diagnostics metrics)
                                          (for [[resource capacity]
                                                (:capacities metrics)
                                                :when (not
                                                       (:constant? capacity))]
                                            {:code :variable-capacity
                                             :resource resource
                                             :min (:min capacity)
                                             :median (:median capacity)
                                             :max (:max capacity)})
                                          (when-not
                                           (get-in mapping
                                                   [:workloads
                                                    :sampling-factor])
                                            [{:code :sampling-unknown}])
                                          (when-let [factor
                                                     (get-in mapping
                                                             [:workloads
                                                              :sampling-factor])]
                                            (when (not= 1.0
                                                        (double factor))
                                              [{:code :sampled-traces
                                                :sampling-factor factor}]))
                                          (when (zero? (:point-count metrics))
                                            [{:code :no-metrics-in-window}])))}
     :discovery {:plimsoll.discovery/schema-version 1
                 :window (:window metrics)
                 :resources resources
                 :workloads workloads
                 :topology topology
                 :unresolved unresolved
                 :diagnostics (vec
                                (concat
                                 (:diagnostics trace)
                                 (:diagnostics metrics)
                                 (for [[resource capacity]
                                       (:capacities metrics)
                                       :when (not (:constant? capacity))]
                                   {:code :variable-capacity
                                    :resource resource
                                    :min (:min capacity)
                                    :median (:median capacity)
                                    :max (:max capacity)})
                                 (when-not
                                 (get-in mapping
                                         [:workloads :sampling-factor])
                                  [{:code :sampling-unknown}])))}}))

(defn import!
  "Preserve and import signal-separated OTLP JSONL into evidence and discovery."
  [study-root traces metrics mapping-file]
  (let [mapping (read-one-edn mapping-file)
        validation (validate-mapping mapping)]
    (when-not (:valid? validation)
      (throw (ex-info "Invalid OTel mapping profile"
                      {:code :invalid-mapping :errors (:errors validation)})))
    (let [trace-import (study/preserve-import!
                        study-root traces :otel-traces
                        {:window (:window mapping)})
          metric-import (study/preserve-import!
                         study-root metrics :otel-metrics
                         {:window (:window mapping)})
          mapping-import (study/preserve-import!
                          study-root mapping-file :otel-mapping
                          {:schema-version mapping-schema-version})
          trace-result (trace-discovery study-root
                                        (study/resolve-path study-root
                                                            (:path trace-import))
                                        mapping)
          metric-result (metric-discovery
                         (study/resolve-path study-root (:path metric-import))
                         mapping)
          assembled (assemble trace-result metric-result
                              [(:id trace-import) (:id metric-import)
                               (:id mapping-import)]
                              mapping)
          parents [(:id trace-import) (:id metric-import) (:id mapping-import)]
          evidence (study/save-edn-artifact! study-root :evidence
                                             (:evidence assembled) parents)
          discovery (study/save-edn-artifact!
                     study-root :discovery (:discovery assembled)
                     [(:id evidence)])]
      {:schemaVersion 1
       :valid true
       :study (:id (study/read-manifest study-root))
       :imports parents
       :evidence (:id evidence)
       :discovery (:id discovery)
       :resources (count (get-in assembled [:discovery :resources]))
       :workloads (count (get-in assembled [:discovery :workloads]))
       :unresolved (count (get-in assembled [:discovery :unresolved]))
       :diagnostics (get-in assembled [:discovery :diagnostics])})))
