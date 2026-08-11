(ns plimsoll.model
  "Versioned model parsing, normalization, and structured validation."
  (:require [plimsoll.core :as pdq]
            [plimsoll.curve :as curve]
            [plimsoll.distribution :as distribution]
            [plimsoll.random :as random]
            [plimsoll.timeline :as timeline]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def schema-version 3)
(def supported-schema-versions #{2 3})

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

(defn- curve-errors [value path {:keys [minimum positive integer stepwise]}]
  (try
    (when (and stepwise (not (curve/stepwise? value)))
      (throw (ex-info "Discrete simulation inputs require a constant or stepwise curve" {})))
    (let [compiled (curve/compile value)
          times (distinct (cons 0.0 (curve/change-times compiled)))]
      (vec
       (mapcat
        (fn [time]
          (let [v (curve/eval-at compiled time)]
            (concat
             (when (and (some? minimum) (< v minimum))
               [(issue path :curve-out-of-range (str "Curve value must be at least " minimum))])
             (when (and positive (not (pos? v)))
               [(issue path :curve-out-of-range "Curve value must be positive")])
             (when (and integer (not (== v (Math/floor v))))
               [(issue path :curve-not-integral "Curve values must be integers")]))))
        times)))
    (catch Exception error
      [(issue path :invalid-curve (.getMessage error))])))

(defn- distribution-errors [value path context]
  (try
    (let [compiled (distribution/compile-distribution value context)]
      (doseq [time (distinct (cons 0.0 (distribution/change-times compiled)))]
        (distribution/validate-at! compiled time)))
    []
    (catch Exception error
      [(issue path :invalid-distribution (.getMessage error))])))

(defn- validate-simulation-run [value]
  (vec
   (concat
    (when (contains? value :duration)
      (when-not (positive-number? (:duration value))
        [(issue [:duration] :invalid-duration ":duration must be positive and finite")]))
    (when (contains? value :sample-period)
      (when-not (positive-number? (:sample-period value))
        [(issue [:sample-period] :invalid-sample-period
                ":sample-period must be positive and finite")]))
    (when (and (positive-number? (:duration value))
               (positive-number? (:sample-period value))
               (> (:sample-period value) (:duration value)))
      [(issue [:sample-period] :sample-period-exceeds-duration
              ":sample-period cannot exceed :duration")])
    (when (contains? value :warm-up)
      (when-not (non-negative-number? (:warm-up value))
        [(issue [:warm-up] :invalid-warm-up ":warm-up must be non-negative and finite")]))
    (when (contains? value :seed)
      (try (random/normalize-seed (:seed value)) []
           (catch Exception error
             [(issue [:seed] :invalid-seed (.getMessage error))])))
    (when (contains? value :start-time)
      (try (timeline/normalize-start-time (:start-time value)) []
           (catch Exception error
             [(issue [:start-time] :invalid-start-time (.getMessage error))])))
    (when (contains? value :display-time-zone)
      (try (timeline/normalize-zone (:display-time-zone value)) []
           (catch Exception error
             [(issue [:display-time-zone] :invalid-time-zone (.getMessage error))])))
    (when (contains? value :time-unit)
      (try (timeline/normalize-unit (:time-unit value)) []
           (catch Exception error
             [(issue [:time-unit] :invalid-time-unit (.getMessage error))]))))))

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
                  ":kind must be :queue, :delay, or :msc")])
        (when (contains? resource :simulation)
          (let [simulation (:simulation resource)]
            (if-not (map? simulation)
              [(issue (conj path :simulation) :wrong-type ":simulation must be a map")]
              (when (contains? simulation :servers)
                (curve-errors (:servers simulation)
                              (conj path :simulation :servers)
                              {:minimum 0.0 :integer true :stepwise true}))))))))))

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
                  ":visits must be non-negative and finite")])
        (when (contains? entry :simulation)
          (let [simulation (:simulation entry)]
            (if-not (map? simulation)
              [(issue (conj path :simulation) :wrong-type ":simulation must be a map")]
              (concat
               (when (contains? simulation :visits)
                 (curve-errors (:visits simulation)
                               (conj path :simulation :visits)
                               {:minimum 0.0}))
               (when (contains? simulation :service-time)
                 (distribution-errors (:service-time simulation)
                                      (conj path :simulation :service-time)
                                      :duration))))))))

      :else
      [(issue path :invalid-demand
              "Demand must be a non-negative number or a map")])))

(defn- validate-class [index class resource-ids]
  (let [path [:classes index]]
    (if-not (map? class)
      [(issue path :wrong-type "Every class must be a map")]
      (let [class-type (:type class)
            demands (:demands class)
            route (:route class)]
        (vec
         (concat
          (required-errors class path [:id :type :demands :route] "Class")
          (when (and (contains? class :id) (not (identifier? (:id class))))
            [(issue (conj path :id) :invalid-identifier
                    "Class :id must be a keyword, symbol, or string")])
          (when (and (contains? class :type) (not (#{:open :closed} class-type)))
            [(issue (conj path :type) :invalid-class-type ":type must be :open or :closed")])
          (when (and (contains? class :demands) (not (map? demands)))
            [(issue (conj path :demands) :wrong-type ":demands must be a map")])
          (when (contains? class :route)
            (cond
              (not (vector? route))
              [(issue (conj path :route) :wrong-type ":route must be a vector")]
              (empty? route)
              [(issue (conj path :route) :empty-route ":route must not be empty")]
              :else
              (concat
               (for [[route-index resource-id] (map-indexed vector route)
                     :when (not (contains? resource-ids resource-id))]
                 (issue (conj path :route route-index) :unknown-resource
                        "Route step names an unknown resource"))
               (when-not (= (count route) (count (distinct route)))
                 [(issue (conj path :route) :duplicate-route-resource
                         "Each route resource must appear exactly once")])
               (when (and (map? demands) (not= (set route) (set (keys demands))))
                 [(issue (conj path :route) :route-demand-mismatch
                         "Route resources must exactly match demand resources")]))))
          (when (= class-type :open)
            (concat
             (required-errors class path [:arrival-rate] "Open class")
             (when (and (contains? class :arrival-rate)
                        (not (non-negative-number? (:arrival-rate class))))
               [(issue (conj path :arrival-rate) :invalid-arrival-rate
                       ":arrival-rate must be non-negative and finite")])
             (for [field [:customers :think-time]
                   :when (contains? class field)]
               (issue (conj path field) :field-not-allowed
                      (str "Open classes do not use " field)))))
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
                         [(issue (conj path :demands resource-id) :unknown-resource
                                 "Demand references an unknown resource")])
                       (validate-demand index resource-id entry)))
                    demands))
          (when (contains? class :entry)
            (concat
             (when-not (identifier? (:entry class))
               [(issue (conj path :entry) :invalid-identifier
                       ":entry must be a keyword, symbol, or string")])
             (when-not (contains? resource-ids (:entry class))
               [(issue (conj path :entry) :unknown-resource ":entry must name a resource")])
             (when (and (map? demands) (not (contains? demands (:entry class))))
               [(issue (conj path :entry) :entry-without-demand
                       ":entry must also appear in the class demand map")])))
          (when (contains? class :simulation)
            (let [simulation (:simulation class)]
              (if-not (map? simulation)
                [(issue (conj path :simulation) :wrong-type ":simulation must be a map")]
                (concat
                 (when (contains? simulation :response-time-sla)
                   (curve-errors (:response-time-sla simulation)
                                 (conj path :simulation :response-time-sla)
                                 {:positive true}))
                 (if (= class-type :open)
                   (concat
                    (when (contains? simulation :interarrival)
                      (distribution-errors (:interarrival simulation)
                                           (conj path :simulation :interarrival)
                                           :interarrival))
                    (for [field [:customers :think-time]
                          :when (contains? simulation field)]
                      (issue (conj path :simulation field) :field-not-allowed
                             (str field " is only valid for closed classes"))))
                   (concat
                    (when (contains? simulation :customers)
                      (curve-errors (:customers simulation)
                                    (conj path :simulation :customers)
                                    {:minimum 0.0 :integer true :stepwise true}))
                    (when (contains? simulation :think-time)
                      (distribution-errors (:think-time simulation)
                                           (conj path :simulation :think-time)
                                           :duration))
                    (when (contains? simulation :interarrival)
                      [(issue (conj path :simulation :interarrival) :field-not-allowed
                              ":interarrival is only valid for open classes")])))))))))))))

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

(defn- queueing-structural-errors [value]
  (if-not (map? value)
    [(issue [] :wrong-type "Model input must contain one EDN map")]
    (let [resources (:resources value)
          classes (:classes value)
          resource-maps (if (sequential? resources) resources [])
          class-maps (if (sequential? classes) classes [])
          resource-ids (set (keep #(when (map? %) (:id %)) resource-maps))]
      (vec
       (concat
        (required-errors value [] [:plimsoll/schema-version :id :resources :classes] "Model")
        (when (and (contains? value :id) (not (identifier? (:id value))))
          [(issue [:id] :invalid-identifier
                  "Model :id must be a keyword, symbol, or string")])
        (when (and (contains? value :plimsoll/schema-version)
                   (not (contains? supported-schema-versions
                                   (:plimsoll/schema-version value))))
          [(issue [:plimsoll/schema-version] :unsupported-schema-version
                  (str "Supported schema versions are "
                       (str/join ", " (sort supported-schema-versions))))])
        (when (and (contains? value :model/type)
                   (not= :queueing (:model/type value)))
          [(issue [:model/type] :invalid-model-type
                  "Ordinary resources/classes models use :model/type :queueing")])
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
                  (map-indexed vector (:edges value))))
        (validate-simulation-run value))))))

(defn- validate-layered-call [path call entry-ids last-activity?]
  (if-not (map? call)
    [(issue path :wrong-type ":call must be a map")]
    (vec
     (concat
      (required-errors call path [:type :destination] "Call")
      (when (and (contains? call :type)
                 (not (#{:synchronous :asynchronous :forwarding} (:type call))))
        [(issue (conj path :type) :invalid-call-type
                ":type must be :synchronous, :asynchronous, or :forwarding")])
      (when (and (contains? call :destination)
                 (not (identifier? (:destination call))))
        [(issue (conj path :destination) :invalid-identifier
                ":destination must be a keyword, symbol, or string")])
      (when (and (contains? call :destination)
                 (not (contains? entry-ids (:destination call))))
        [(issue (conj path :destination) :unknown-entry
                "Call destination must name an entry")])
      (when (and (contains? call :visits)
                 (not (non-negative-number? (:visits call))))
        [(issue (conj path :visits) :invalid-visits
                ":visits must be non-negative and finite")])
      (when (and (= :forwarding (:type call)) (not last-activity?))
        [(issue path :forwarding-call-not-last
                "A forwarding call must be the entry's last activity")])))))

(defn- validate-layered-activity
  [task-index entry-index activity-index activity task-host resource-ids entry-ids last-activity?]
  (let [path [:tasks task-index :entries entry-index :activities activity-index]]
    (if-not (map? activity)
      [(issue path :wrong-type "Every activity must be a map")]
      (let [service? (contains? activity :service-time)
            call? (contains? activity :call)
            resource-id (or (:resource activity) task-host)]
        (vec
         (concat
          (required-errors activity path [:id] "Activity")
          (when (and (contains? activity :id) (not (identifier? (:id activity))))
            [(issue (conj path :id) :invalid-identifier
                    "Activity :id must be a keyword, symbol, or string")])
          (when-not (or service? call?)
            [(issue path :empty-activity
                    "Activity requires :service-time, :call, or both")])
          (when (and service? (not (non-negative-number? (:service-time activity))))
            [(issue (conj path :service-time) :invalid-service-time
                    ":service-time must be non-negative and finite")])
          (when (and (contains? activity :resource)
                     (not (identifier? (:resource activity))))
            [(issue (conj path :resource) :invalid-identifier
                    ":resource must be a keyword, symbol, or string")])
          (when (and service? (nil? resource-id))
            [(issue (conj path :resource) :missing-execution-resource
                    "Service activity requires :resource or a task :host")])
          (when (and service? resource-id (not (contains? resource-ids resource-id)))
            [(issue (conj path (if (:resource activity) :resource :service-time))
                    :unknown-resource
                    "Service activity execution resource is unknown")])
          (when call?
            (validate-layered-call (conj path :call) (:call activity)
                                   entry-ids last-activity?))
          (when (contains? activity :simulation)
            (let [simulation (:simulation activity)]
              (if-not (map? simulation)
                [(issue (conj path :simulation) :wrong-type
                        ":simulation must be a map")]
                (when (contains? simulation :service-time)
                  (distribution-errors (:service-time simulation)
                                       (conj path :simulation :service-time)
                                       :duration)))))))))))

(defn- validate-layered-task [index task resource-ids entry-ids]
  (let [path [:tasks index]]
    (if-not (map? task)
      [(issue path :wrong-type "Every task must be a map")]
      (let [entries (:entries task)
            entry-maps (if (sequential? entries) entries [])]
        (vec
         (concat
          (required-errors task path [:id :entries] "Task")
          (when (and (contains? task :id) (not (identifier? (:id task))))
            [(issue (conj path :id) :invalid-identifier
                    "Task :id must be a keyword, symbol, or string")])
          (when (and (contains? task :multiplicity)
                     (not (or (= :infinite (:multiplicity task))
                              (and (integer? (:multiplicity task))
                                   (pos? (:multiplicity task))))))
            [(issue (conj path :multiplicity) :invalid-task-multiplicity
                    ":multiplicity must be a positive integer or :infinite")])
          (when (and (contains? task :host)
                     (not (identifier? (:host task))))
            [(issue (conj path :host) :invalid-identifier
                    "Task :host must be a keyword, symbol, or string")])
          (when (and (contains? task :host)
                     (not (contains? resource-ids (:host task))))
            [(issue (conj path :host) :unknown-resource
                    "Task :host must name a resource")])
          (when (and (contains? task :entries) (not (sequential? entries)))
            [(issue (conj path :entries) :wrong-type
                    ":entries must be a vector or list")])
          (when (and (sequential? entries) (empty? entries))
            [(issue (conj path :entries) :empty-collection
                    "Task requires at least one entry")])
          (for [id (duplicate-values (keep #(when (map? %) (:id %)) entry-maps))]
            (issue (conj path :entries) :duplicate-entry-id
                   (str "Entry id must be unique: " id)))
          (mapcat
           (fn [[entry-index entry]]
             (let [entry-path (conj path :entries entry-index)]
               (if-not (map? entry)
                 [(issue entry-path :wrong-type "Every entry must be a map")]
                 (let [activities (:activities entry)
                       activity-maps (if (sequential? activities) activities [])]
                   (concat
                    (required-errors entry entry-path [:id :activities] "Entry")
                    (when (and (contains? entry :id) (not (identifier? (:id entry))))
                      [(issue (conj entry-path :id) :invalid-identifier
                              "Entry :id must be a keyword, symbol, or string")])
                    (when (and (contains? entry :activities)
                               (not (sequential? activities)))
                      [(issue (conj entry-path :activities) :wrong-type
                              ":activities must be a vector or list")])
                    (when (and (sequential? activities) (empty? activities))
                      [(issue (conj entry-path :activities) :empty-collection
                              "Entry requires at least one activity")])
                    (for [id (duplicate-values
                              (keep #(when (map? %) (:id %)) activity-maps))]
                      (issue (conj entry-path :activities) :duplicate-activity-id
                             (str "Activity id must be unique within an entry: " id)))
                    (mapcat
                     (fn [[activity-index activity]]
                       (validate-layered-activity
                        index entry-index activity-index activity (:host task)
                        resource-ids entry-ids
                        (= activity-index (dec (count activity-maps)))))
                     (map-indexed vector activity-maps)))))))
           (map-indexed vector entry-maps))))))))

(defn- validate-layered-workload [index workload entry-ids]
  (let [path [:workloads index]]
    (if-not (map? workload)
      [(issue path :wrong-type "Every workload must be a map")]
      (let [workload-type (:type workload)]
        (vec
         (concat
          (required-errors workload path [:id :type :entry] "Workload")
          (when (and (contains? workload :id) (not (identifier? (:id workload))))
            [(issue (conj path :id) :invalid-identifier
                    "Workload :id must be a keyword, symbol, or string")])
          (when (and (contains? workload :type)
                     (not (#{:open :closed} workload-type)))
            [(issue (conj path :type) :invalid-workload-type
                    ":type must be :open or :closed")])
          (when (and (contains? workload :entry)
                     (not (contains? entry-ids (:entry workload))))
            [(issue (conj path :entry) :unknown-entry
                    "Workload :entry must name an entry")])
          (when (= :open workload-type)
            (concat
             (required-errors workload path [:arrival-rate] "Open workload")
             (when (and (contains? workload :arrival-rate)
                        (not (non-negative-number? (:arrival-rate workload))))
               [(issue (conj path :arrival-rate) :invalid-arrival-rate
                       ":arrival-rate must be non-negative and finite")])
             (for [field [:customers :think-time]
                   :when (contains? workload field)]
               (issue (conj path field) :field-not-allowed
                      (str "Open workloads do not use " field)))))
          (when (= :closed workload-type)
            (concat
             (required-errors workload path [:customers] "Closed workload")
             (when (and (contains? workload :customers)
                        (not (and (integer? (:customers workload))
                                  (not (neg? (:customers workload))))))
               [(issue (conj path :customers) :invalid-customer-count
                       ":customers must be a non-negative integer")])
             (when (and (contains? workload :think-time)
                        (not (non-negative-number? (:think-time workload))))
               [(issue (conj path :think-time) :invalid-think-time
                       ":think-time must be non-negative and finite")])
             (when (contains? workload :arrival-rate)
               [(issue (conj path :arrival-rate) :field-not-allowed
                       "Closed workloads do not use :arrival-rate")])))
          (when (and (contains? workload :response-time-sla)
                     (not (positive-number? (:response-time-sla workload))))
            [(issue (conj path :response-time-sla) :invalid-response-time-sla
                    ":response-time-sla must be positive and finite")])))))))

(defn- blocking-call-cycle? [tasks]
  (let [graph
        (into {}
              (for [task tasks
                    entry (:entries task)
                    :when (map? entry)]
                [(:id entry)
                 (vec
                  (for [activity (:activities entry)
                        :let [call (:call activity)]
                        :when (and (map? call)
                                   (#{:synchronous :forwarding} (:type call))) ]
                    (:destination call)))]))]
    (letfn [(cycle-from? [node path]
              (cond
                (contains? path node) true
                (nil? node) false
                :else (some #(cycle-from? % (conj path node)) (get graph node))))]
      (boolean (some #(cycle-from? % #{}) (keys graph))))))

(defn- layered-structural-errors [value]
  (let [resources (:resources value)
        tasks (:tasks value)
        workloads (:workloads value)
        resource-maps (if (sequential? resources) resources [])
        task-maps (if (sequential? tasks) tasks [])
        workload-maps (if (sequential? workloads) workloads [])
        resource-ids (set (keep #(when (map? %) (:id %)) resource-maps))
        entry-ids (set (for [task task-maps
                             entry (if (and (map? task) (sequential? (:entries task)))
                                     (:entries task) [])
                             :when (map? entry)]
                         (:id entry)))]
    (vec
     (concat
      (required-errors value []
                       [:plimsoll/schema-version :model/type :id :resources :tasks :workloads]
                       "Layered model")
      (when (not= 3 (:plimsoll/schema-version value))
        [(issue [:plimsoll/schema-version] :unsupported-layered-schema-version
                "Layered models require schema version 3")])
      (when (not= :layered (:model/type value))
        [(issue [:model/type] :invalid-model-type
                "Layered models require :model/type :layered")])
      (when (and (contains? value :id) (not (identifier? (:id value))))
        [(issue [:id] :invalid-identifier
                "Model :id must be a keyword, symbol, or string")])
      (when (contains? value :classes)
        [(issue [:classes] :field-not-allowed
                "Layered models use :workloads and :tasks, not :classes")])
      (when-not (sequential? resources)
        [(issue [:resources] :wrong-type ":resources must be a vector or list")])
      (when (and (sequential? resources) (empty? resources))
        [(issue [:resources] :empty-collection "Model requires at least one resource")])
      (mapcat (fn [[index resource]] (validate-resource index resource))
              (map-indexed vector resource-maps))
      (for [id (duplicate-values (keep #(when (map? %) (:id %)) resource-maps))]
        (issue [:resources] :duplicate-resource-id
               (str "Resource id must be unique: " id)))
      (when-not (sequential? tasks)
        [(issue [:tasks] :wrong-type ":tasks must be a vector or list")])
      (when (and (sequential? tasks) (empty? tasks))
        [(issue [:tasks] :empty-collection "Layered model requires at least one task")])
      (for [id (duplicate-values (keep #(when (map? %) (:id %)) task-maps))]
        (issue [:tasks] :duplicate-task-id (str "Task id must be unique: " id)))
      (for [id (duplicate-values
                (for [task task-maps
                      entry (if (and (map? task) (sequential? (:entries task)))
                              (:entries task) [])
                      :when (map? entry)]
                  (:id entry)))]
        (issue [:tasks] :duplicate-entry-id
               (str "Entry id must be globally unique: " id)))
      (mapcat (fn [[index task]]
                (validate-layered-task index task resource-ids entry-ids))
              (map-indexed vector task-maps))
      (when-not (sequential? workloads)
        [(issue [:workloads] :wrong-type ":workloads must be a vector or list")])
      (when (and (sequential? workloads) (empty? workloads))
        [(issue [:workloads] :empty-collection
                "Layered model requires at least one workload")])
      (for [id (duplicate-values (keep #(when (map? %) (:id %)) workload-maps))]
        (issue [:workloads] :duplicate-workload-id
               (str "Workload id must be unique: " id)))
      (mapcat (fn [[index workload]]
                (validate-layered-workload index workload entry-ids))
              (map-indexed vector workload-maps))
      (when (blocking-call-cycle? task-maps)
        [(issue [:tasks] :blocking-call-cycle
                "Synchronous and forwarding call dependencies must be acyclic")])
      (validate-simulation-run value)))))

(defn- structural-errors [value]
  (if-not (map? value)
    [(issue [] :wrong-type "Model input must contain one EDN map")]
    (if (= :layered (:model/type value))
      (layered-structural-errors value)
      (queueing-structural-errors value))))

(defn- queueing-model-warnings [value]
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

(defn- layered-model-warnings [value]
  (let [resources (filter map? (if (sequential? (:resources value))
                                 (:resources value) []))
        tasks (filter map? (if (sequential? (:tasks value)) (:tasks value) []))
        used (set
              (concat
               (keep :host tasks)
               (for [task tasks
                     entry (:entries task)
                     activity (:activities entry)
                     :when (:resource activity)]
                 (:resource activity))))]
    (vec
     (for [[index resource] (map-indexed vector resources)
           :when (not (contains? used (:id resource)))]
       (issue [:resources index] :unused-resource
              (str "No task or activity uses resource " (:id resource)))))))

(defn- model-warnings [value]
  (if (= :layered (:model/type value))
    (layered-model-warnings value)
    (queueing-model-warnings value)))

(defn validate-model
  "Return {:valid? :errors :warnings} for an unnormalized model value."
  [value]
  (let [errors (vec (structural-errors value))]
    {:valid? (empty? errors)
     :errors errors
     :warnings (model-warnings value)}))

(defn normalize-model
  "Apply model defaults after successful validation."
  [value]
  (if (= :layered (:model/type value))
    (assoc value
           :resources (mapv (fn [resource]
                              (pdq/resource (:id resource) (dissoc resource :id)))
                            (:resources value))
           :tasks
           (mapv (fn [task]
                   (-> (merge {:multiplicity 1} task)
                       (update :entries
                               (fn [entries]
                                 (mapv (fn [entry]
                                         (update entry :activities
                                                 (fn [activities]
                                                   (mapv (fn [activity]
                                                           (cond-> activity
                                                             (:call activity)
                                                             (update :call #(merge {:visits 1.0} %))))
                                                         activities))))
                                       entries)))))
                 (:tasks value))
           :workloads (mapv (fn [workload]
                              (if (= :closed (:type workload))
                                (merge {:think-time 0.0} workload)
                                workload))
                            (:workloads value)))
    (cond->
     (assoc value
            :resources (mapv (fn [resource]
                               (pdq/resource (:id resource) (dissoc resource :id)))
                             (:resources value))
            :classes (mapv (fn [class]
                             (if (= :closed (:type class))
                               (merge {:think-time 0.0} class)
                               class))
                           (:classes value)))
      (= 3 (:plimsoll/schema-version value)) (assoc :model/type :queueing))))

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
