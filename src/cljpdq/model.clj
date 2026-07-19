(ns cljpdq.model
  "Versioned model parsing, normalization, and structured validation."
  (:require [cljpdq.core :as pdq]
            [clojure.edn :as edn]
            [clojure.java.io :as io]))

(def schema-version 1)

(defn- issue [path code message]
  {:path (vec path) :code code :message message})

(defn- finite-number? [value]
  (and (number? value) (Double/isFinite (double value))))

(defn- non-negative-number? [value]
  (and (finite-number? value) (not (neg? value))))

(defn- positive-number? [value]
  (and (finite-number? value) (pos? value)))

(defn- identifier? [value]
  (or (keyword? value) (symbol? value) (string? value)))

(defn- duplicate-values [values]
  (->> values frequencies (keep (fn [[value count]] (when (> count 1) value)))))

(defn- required-errors [value path fields description]
  (for [field fields
        :when (not (contains? value field))]
    (issue (conj path field) :missing-required-field
           (str description " requires " field))))

(defn- validate-resource [index resource]
  (let [path [:resources index]]
    (if-not (map? resource)
      [(issue path :wrong-type "Every resource must be a map")]
      (vec
       (concat
        (required-errors resource path [:id] "Resource")
        (when (and (contains? resource :id) (not (identifier? (:id resource))))
          [(issue (conj path :id) :invalid-identifier
                  "Resource :id must be a keyword, symbol, or string")])
        (when (and (contains? resource :servers)
                   (not (and (integer? (:servers resource))
                             (pos? (:servers resource)))))
          [(issue (conj path :servers) :invalid-server-count
                  ":servers must be a positive integer")])
        (when (and (contains? resource :kind)
                   (not (#{:queue :delay :msc} (:kind resource))))
          [(issue (conj path :kind) :invalid-resource-kind
                  ":kind must be :queue, :delay, or :msc")]))))))

(defn- validate-demand [class-index resource-id entry]
  (let [path [:classes class-index :demands resource-id]]
    (cond
      (number? entry)
      (when-not (non-negative-number? entry)
        [(issue path :invalid-demand "Numeric service demand must be non-negative and finite")])

      (map? entry)
      (vec
       (concat
        (required-errors entry path [:service-time] "Demand entry")
        (when (and (contains? entry :service-time)
                   (not (non-negative-number? (:service-time entry))))
          [(issue (conj path :service-time) :invalid-service-time
                  ":service-time must be non-negative and finite")])
        (when (and (contains? entry :visits)
                   (not (non-negative-number? (:visits entry))))
          [(issue (conj path :visits) :invalid-visits
                  ":visits must be non-negative and finite")])))

      :else
      [(issue path :invalid-demand
              "Demand must be a non-negative number or a map")])))

(defn- validate-class [index class resource-ids]
  (let [path [:classes index]]
    (if-not (map? class)
      [(issue path :wrong-type "Every class must be a map")]
      (let [class-type (:type class)
            demands (:demands class)]
        (vec
         (concat
          (required-errors class path [:id :type :demands] "Class")
          (when (and (contains? class :id) (not (identifier? (:id class))))
            [(issue (conj path :id) :invalid-identifier
                    "Class :id must be a keyword, symbol, or string")])
          (when (and (contains? class :type)
                     (not (#{:open :closed} class-type)))
            [(issue (conj path :type) :invalid-class-type
                    ":type must be :open or :closed")])
          (when (and (contains? class :demands) (not (map? demands)))
            [(issue (conj path :demands) :wrong-type ":demands must be a map")])
          (when (= class-type :open)
            (concat
             (required-errors class path [:arrival-rate] "Open class")
             (when (and (contains? class :arrival-rate)
                        (not (non-negative-number? (:arrival-rate class))))
               [(issue (conj path :arrival-rate) :invalid-arrival-rate
                       ":arrival-rate must be non-negative and finite")])
             (when (contains? class :customers)
               [(issue (conj path :customers) :field-not-allowed
                       "Open classes do not use :customers")])
             (when (contains? class :think-time)
               [(issue (conj path :think-time) :field-not-allowed
                       "Open classes do not use :think-time")])))
          (when (= class-type :closed)
            (concat
             (required-errors class path [:customers] "Closed class")
             (when (and (contains? class :customers)
                        (not (and (integer? (:customers class))
                                  (not (neg? (:customers class))))))
               [(issue (conj path :customers) :invalid-customer-count
                       ":customers must be a non-negative integer")])
             (when (and (contains? class :think-time)
                        (not (non-negative-number? (:think-time class))))
               [(issue (conj path :think-time) :invalid-think-time
                       ":think-time must be non-negative and finite")])
             (when (contains? class :arrival-rate)
               [(issue (conj path :arrival-rate) :field-not-allowed
                       "Closed classes do not use :arrival-rate")])))
          (when (and (contains? class :response-time-sla)
                     (not (positive-number? (:response-time-sla class))))
            [(issue (conj path :response-time-sla) :invalid-response-time-sla
                    ":response-time-sla must be positive and finite")])
          (when (map? demands)
            (mapcat (fn [[resource-id entry]]
                      (concat
                       (when-not (contains? resource-ids resource-id)
                         [(issue (conj path :demands resource-id)
                                 :unknown-resource
                                 "Demand references an unknown resource")])
                       (validate-demand index resource-id entry)))
                    demands))
          (when (contains? class :entry)
            (concat
             (when-not (identifier? (:entry class))
               [(issue (conj path :entry) :invalid-identifier
                       ":entry must be a keyword, symbol, or string")])
             (when-not (contains? resource-ids (:entry class))
               [(issue (conj path :entry) :unknown-resource
                       ":entry must name a resource")])
             (when (and (map? demands) (not (contains? demands (:entry class))))
               [(issue (conj path :entry) :entry-without-demand
                       ":entry must also appear in the class demand map")])))))))))

(defn- validate-edge [index edge resource-ids]
  (let [path [:edges index]]
    (if-not (map? edge)
      [(issue path :wrong-type "Every edge must be a map")]
      (vec
       (concat
        (required-errors edge path [:source :target] "Edge")
        (when (and (contains? edge :id) (not (identifier? (:id edge))))
          [(issue (conj path :id) :invalid-identifier
                  "Edge :id must be a keyword, symbol, or string")])
        (when (and (contains? edge :source)
                   (not (contains? resource-ids (:source edge))))
          [(issue (conj path :source) :unknown-resource
                  "Edge source must name a resource")])
        (when (and (contains? edge :target)
                   (not (contains? resource-ids (:target edge))))
          [(issue (conj path :target) :unknown-resource
                  "Edge target must name a resource")])
        (when (and (contains? edge :closed)
                   (not (boolean? (:closed edge))))
          [(issue (conj path :closed) :wrong-type ":closed must be boolean")])
        (when (and (contains? edge :label)
                   (not (string? (:label edge))))
          [(issue (conj path :label) :wrong-type ":label must be a string")]))))))

(defn- structural-errors [value]
  (if-not (map? value)
    [(issue [] :wrong-type "Model input must contain one EDN map")]
    (let [resources (:resources value)
          classes (:classes value)
          resource-maps (if (sequential? resources) resources [])
          class-maps (if (sequential? classes) classes [])
          resource-ids (set (keep #(when (map? %) (:id %)) resource-maps))]
      (vec
       (concat
        (required-errors value [] [:id :resources :classes] "Model")
        (when (and (contains? value :id) (not (identifier? (:id value))))
          [(issue [:id] :invalid-identifier
                  "Model :id must be a keyword, symbol, or string")])
        (when (and (contains? value :cljpdq/schema-version)
                   (not= schema-version (:cljpdq/schema-version value)))
          [(issue [:cljpdq/schema-version] :unsupported-schema-version
                  (str "Supported schema version is " schema-version))])
        (when (and (contains? value :resources) (not (sequential? resources)))
          [(issue [:resources] :wrong-type ":resources must be a vector or list")])
        (when (and (sequential? resources) (empty? resources))
          [(issue [:resources] :empty-collection "Model requires at least one resource")])
        (mapcat (fn [[index resource]] (validate-resource index resource))
                (map-indexed vector resource-maps))
        (for [id (duplicate-values (keep #(when (map? %) (:id %)) resource-maps))]
          (issue [:resources] :duplicate-resource-id
                 (str "Resource id must be unique: " id)))
        (when (and (contains? value :classes) (not (sequential? classes)))
          [(issue [:classes] :wrong-type ":classes must be a vector or list")])
        (when (and (sequential? classes) (empty? classes))
          [(issue [:classes] :empty-collection "Model requires at least one class")])
        (mapcat (fn [[index class]] (validate-class index class resource-ids))
                (map-indexed vector class-maps))
        (for [id (duplicate-values (keep #(when (map? %) (:id %)) class-maps))]
          (issue [:classes] :duplicate-class-id
                 (str "Class id must be unique: " id)))
        (when (and (contains? value :edges) (not (sequential? (:edges value))))
          [(issue [:edges] :wrong-type ":edges must be a vector or list")])
        (when (sequential? (:edges value))
          (mapcat (fn [[index edge]] (validate-edge index edge resource-ids))
                  (map-indexed vector (:edges value)))))))))

(defn- msc-errors [value]
  (when (map? value)
    (let [resources (filter map? (if (sequential? (:resources value))
                                   (:resources value) []))
          classes (filter map? (if (sequential? (:classes value))
                                 (:classes value) []))
          msc-resources (filter #(= :msc (:kind %)) resources)]
      (when (and (seq msc-resources)
                 (not (and (= 1 (count resources))
                           (= 1 (count classes))
                           (= :closed (:type (first classes))))))
        [(issue [:resources] :unsupported-msc-shape
                ":msc requires exactly one resource and one closed class")]))))

(defn- model-warnings [value]
  (if-not (map? value)
    []
    (let [resources (filter map? (if (sequential? (:resources value))
                                   (:resources value) []))
          classes (filter map? (if (sequential? (:classes value))
                                 (:classes value) []))
          class-ids (set (map :id classes))
          demanded (set (mapcat #(keys (if (map? (:demands %)) (:demands %) {}))
                                classes))
          edges (filter map? (if (sequential? (:edges value)) (:edges value) []))
          branch-groups (vals (group-by (fn [edge]
                                          [(or (:class-id edge) (:class edge))
                                           (:source edge)])
                                        edges))]
      (vec
       (concat
        (for [[index class] (map-indexed vector classes)
              :when (and (map? (:demands class)) (empty? (:demands class)))]
          (issue [:classes index :demands] :class-without-demand
                 "Class has no service demand"))
        (for [[index resource] (map-indexed vector resources)
              :when (not (contains? demanded (:id resource)))]
          (issue [:resources index] :unused-resource
                 (str "No class has demand at resource " (:id resource))))
        (for [[index edge] (map-indexed vector edges)
              :let [edge-class (or (:class-id edge) (:class edge))]
              :when (and edge-class (not (contains? class-ids edge-class)))]
          (issue [:edges index] :unknown-edge-class
                 (str "Display edge names unknown class " edge-class)))
        (for [group branch-groups
              :when (> (count (set (map :target group))) 1)]
          (issue [:edges] :parallel-branches-summed
                 "Parallel display branches do not change solving; response times are summed")))))))

(defn validate-model
  "Return {:valid? :errors :warnings} for an unnormalized model value."
  [value]
  (let [errors (vec (concat (structural-errors value) (msc-errors value)))]
    {:valid? (empty? errors)
     :errors errors
     :warnings (model-warnings value)}))

(defn normalize-model
  "Apply model defaults after successful validation."
  [value]
  (assoc value
         :resources (mapv (fn [resource]
                            (pdq/resource (:id resource) (dissoc resource :id)))
                          (:resources value))
         :classes (mapv (fn [class]
                          (if (= :closed (:type class))
                            (merge {:think-time 0.0} class)
                            class))
                        (:classes value))))

(defn prepare-model
  "Validate and, when valid, normalize a parsed EDN value."
  [value]
  (let [validation (validate-model value)]
    (cond-> validation
      (:valid? validation) (assoc :model (normalize-model value)))))

(defn read-model
  "Read a path or reader and return structured validation plus normalized model."
  ([path] (read-model path nil))
  ([path reader]
   (try
     (let [source (if (= path "-")
                    reader
                    (io/reader path))]
       (when-not source
         (throw (ex-info "stdin reader is required" {:code :missing-reader})))
       (let [close? (not= path "-")]
         (try
           (let [pushback (if (instance? java.io.PushbackReader source)
                            source
                            (java.io.PushbackReader. source))
                 value (edn/read {:eof ::eof} pushback)
                 trailing (when-not (= value ::eof)
                            (edn/read {:eof ::eof} pushback))]
             (cond
               (= value ::eof)
               {:valid? false
                :errors [(issue [] :empty-model "Model input is empty")]
                :warnings []}

               (not= trailing ::eof)
               {:valid? false
                :errors [(issue [] :multiple-edn-values
                                "Model input must contain exactly one EDN value")]
                :warnings []}

               :else (prepare-model value)))
           (finally
             (when close? (.close source))))))
     (catch java.io.FileNotFoundException _
       {:valid? false
        :errors [(issue [] :model-not-found (str "Model file not found: " path))]
        :warnings []})
     (catch Exception error
       {:valid? false
        :errors [(issue [] (or (:code (ex-data error)) :invalid-edn)
                        (str "Could not read model: " (.getMessage error)))]
        :warnings []}))))
