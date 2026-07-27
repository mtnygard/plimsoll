(ns plimsoll.discovery
  "Analyst review, readiness, baseline materialization, and first solve."
  (:require [plimsoll.runner :as runner]
            [plimsoll.study :as study]
            [clojure.string :as str]))

(defn semantic-target
  "Normalize JSON- or EDN-originated semantic targets."
  [target]
  (cond-> {:entity (keyword (name (or (:entity target) (get target "entity"))))
           :id (str (or (:id target) (get target "id")))
           :field (keyword (name (or (:field target) (get target "field"))))}
    (or (:resource target) (get target "resource"))
    (assoc :resource (str (or (:resource target) (get target "resource"))))))

(defn- normalize-disposition [value]
  (when value (keyword (name value))))

(defn normalize-decision [decision]
  (let [target (semantic-target (or (:target decision) (get decision "target")))
        disposition (normalize-disposition
                     (or (:disposition decision) (get decision "disposition")))
        value-present? (or (contains? decision :value)
                           (contains? decision "value"))
        value (if (contains? decision :value)
                (:value decision)
                (get decision "value"))]
    (cond-> {:target target
             :disposition disposition
             :rationale (str (or (:rationale decision)
                                 (get decision "rationale")
                                 ""))}
      value-present? (assoc :value value)
      (or (:range decision) (get decision "range"))
      (assoc :range (or (:range decision) (get decision "range")))
      (or (:alternatives decision) (get decision "alternatives"))
      (assoc :alternatives (vec (or (:alternatives decision)
                                    (get decision "alternatives"))))
      (or (:evidence-refs decision) (get decision "evidenceRefs"))
      (assoc :evidence-refs
             (vec (or (:evidence-refs decision)
                      (get decision "evidenceRefs")))))))

(defn- active-data [root type]
  (when-let [descriptor (study/active-artifact root type)]
    (study/read-artifact root descriptor)))

(defn current-discovery [root]
  (or (active-data root :discovery)
      (throw (ex-info "Study has no discovery artifact"
                      {:code :discovery-not-found}))))

(defn current-evidence [root]
  (active-data root :evidence))

(defn current-assumptions [root]
  (active-data root :assumptions))

(defn save-review!
  "Persist a complete, immutable analyst-decision revision."
  [root expected-revision decisions]
  (let [discovery-descriptor (study/active-artifact root :discovery)]
    (when-not discovery-descriptor
      (throw (ex-info "Study has no discovery to review"
                      {:code :discovery-not-found})))
    (let [normalized (mapv normalize-decision decisions)
          invalid (keep-indexed
                   (fn [index decision]
                     (when-not (#{:accepted :edited :rejected :unresolved}
                                (:disposition decision))
                       index))
                   normalized)]
      (when (seq invalid)
        (throw (ex-info "One or more review dispositions are invalid"
                        {:code :invalid-review :indexes (vec invalid)})))
      (let [descriptor
            (study/save-edn-artifact!
             root :assumptions
             {:plimsoll.assumptions/schema-version 1
              :base-discovery (:id discovery-descriptor)
              :decisions normalized}
             [(:id discovery-descriptor)]
             expected-revision)]
        {:schemaVersion 1
         :valid true
         :assumptions (:id descriptor)
         :revision (:revision (study/read-manifest root))}))))

(defn- decision-index [assumptions]
  (into {}
        (for [decision (:decisions assumptions)
              :let [normalized (update decision :target semantic-target)]
              :when (#{:accepted :edited} (:disposition normalized))]
          [(:target normalized) normalized])))

(defn- find-resource [discovery id]
  (some #(when (= (str id) (str (:id %))) %) (:resources discovery)))

(defn- find-workload [discovery id]
  (some #(when (= (str id) (str (:id %))) %) (:workloads discovery)))

(defn candidate-value [discovery target]
  (let [{:keys [entity id field resource]} (semantic-target target)]
    (case entity
      :resource
      (get (find-resource discovery id) field)

      :workload
      (let [workload (find-workload discovery id)]
        (if resource
          (get-in workload [:demands resource field])
          (get workload field)))

      nil)))

(defn- accepted-value [decisions discovery target]
  (let [target (semantic-target target)]
    (when-let [decision (get decisions target)]
      (if (contains? decision :value)
        (:value decision)
        (candidate-value discovery target)))))

(defn readiness
  "Return blocking semantic targets after applying an assumption revision."
  ([discovery assumptions]
   (let [decisions (decision-index (or assumptions {:decisions []}))
         blockers (transient [])
         block! #(conj! blockers (semantic-target %))
         included-workload-count (volatile! 0)
         included-resources
         (reduce
          (fn [ids resource]
            (let [id (:id resource)
                  include-target {:entity :resource :id id :field :included}
                  included (accepted-value decisions discovery include-target)]
              (if (true? included)
                (do
                  (doseq [field [:kind :servers]]
                    (when (nil? (accepted-value
                                 decisions discovery
                                 {:entity :resource :id id :field field}))
                      (block! {:entity :resource :id id :field field})))
                  (conj ids id))
                (do
                  (when (nil? included) (block! include-target))
                  ids))))
          #{} (:resources discovery))]
     (doseq [workload (:workloads discovery)
             :let [id (:id workload)
                   include-target {:entity :workload :id id :field :included}
                   included (accepted-value decisions discovery include-target)]]
       (cond
         (nil? included) (block! include-target)
         (true? included)
         (do
           (vswap! included-workload-count inc)
           (doseq [field [:type :arrival-rate :route]]
             (when (nil? (accepted-value
                          decisions discovery
                          {:entity :workload :id id :field field}))
               (block! {:entity :workload :id id :field field})))
           (let [type-value (accepted-value
                             decisions discovery
                             {:entity :workload :id id :field :type})
                 type (when type-value (keyword (name type-value)))
                 route (accepted-value decisions discovery
                                       {:entity :workload :id id :field :route})]
             (when-not (= :open type)
               (block! {:entity :workload :id id :field :type}))
             (when (and route
                        (some #(not (contains? included-resources (str %))) route))
               (block! {:entity :workload :id id :field :route}))
             (doseq [resource (or route [])]
               (doseq [field [:visits :service-time]]
                 (when (nil? (accepted-value
                              decisions discovery
                              {:entity :workload :id id
                               :field field :resource (str resource)}))
                   (block! {:entity :workload :id id
                            :field field :resource (str resource)}))))))))
     (when (empty? included-resources)
       (block! {:entity :resource :id "*" :field :included}))
     (when (zero? @included-workload-count)
       (block! {:entity :workload :id "*" :field :included}))
     (let [blocking (vec (distinct (persistent! blockers)))]
       {:ready (empty? blocking)
        :blocking blocking
        :blockingCount (count blocking)}))))

(defn- safe-keyword [value]
  (let [slug (-> (str value)
                 str/lower-case
                 (str/replace #"[^a-z0-9._-]+" "-")
                 (str/replace #"(^-+|-+$)" ""))]
    (keyword (if (str/blank? slug) "unnamed" slug))))

(defn materialize
  "Create a clean schema-v2 model from a ready discovery and assumptions."
  [study-id discovery assumptions]
  (let [readiness-result (readiness discovery assumptions)]
    (when-not (:ready readiness-result)
      (throw (ex-info "Discovery is not ready for baseline acceptance"
                      {:code :not-ready
                       :blocking (:blocking readiness-result)})))
    (let [decisions (decision-index assumptions)
          included-resources
          (vec
           (for [resource (:resources discovery)
                 :let [id (:id resource)]
                 :when (true? (accepted-value
                               decisions discovery
                               {:entity :resource :id id :field :included}))]
             {:id (safe-keyword id)
              :kind (keyword (name (accepted-value
                                    decisions discovery
                                    {:entity :resource :id id :field :kind})))
              :servers (long (accepted-value
                              decisions discovery
                              {:entity :resource :id id :field :servers}))}))
          included-ids (set (map :id included-resources))
          classes
          (vec
           (for [workload (:workloads discovery)
                 :let [id (:id workload)]
                 :when (true? (accepted-value
                               decisions discovery
                               {:entity :workload :id id :field :included}))
                 :let [route-strings
                       (accepted-value decisions discovery
                                       {:entity :workload :id id :field :route})
                       route (mapv safe-keyword route-strings)
                       demands
                       (into {}
                             (for [resource route-strings
                                   :let [visits
                                         (double
                                          (accepted-value
                                           decisions discovery
                                           {:entity :workload :id id
                                            :field :visits
                                            :resource (str resource)}))
                                         service-time
                                         (double
                                          (accepted-value
                                           decisions discovery
                                           {:entity :workload :id id
                                            :field :service-time
                                            :resource (str resource)}))]]
                               [(safe-keyword resource)
                                {:visits visits :service-time service-time}]))]]
             {:id (safe-keyword id)
              :type :open
              :arrival-rate
              (double (accepted-value
                       decisions discovery
                       {:entity :workload :id id :field :arrival-rate}))
              :entry (safe-keyword (:entry workload))
              :route route
              :demands demands}))
          edges
          (vec
           (for [edge (:topology discovery)
                 :let [source (safe-keyword (:source edge))
                       target (safe-keyword (:target edge))]
                 :when (and (included-ids source) (included-ids target))]
             {:source source :target target
              :label (str (:observations edge) " observed calls")}))]
      {:plimsoll/schema-version 2
       :id (safe-keyword study-id)
       :time-unit :seconds
       :resources included-resources
       :classes classes
       :edges edges})))

(defn- observed-comparisons [discovery result]
  (vec
   (concat
    (for [workload (:workloads discovery)
          :let [observed (:arrival-rate workload)
                modeled (get-in result [:classes (:id workload) :throughput])]
          :when (and (number? observed) (number? modeled))]
      {:target {:entity :workload :id (:id workload) :field :throughput}
       :observed observed
       :modeled modeled
       :unit :per-second
       :delta (- modeled observed)
       :relative-delta (when-not (zero? observed)
                         (/ (- modeled observed) observed))})
    (for [resource (:resources discovery)
          :let [observed (get-in resource [:observed :utilization])
                modeled (get-in result [:nodes (:id resource)
                                        :utilizationPerServer])]
          :when (and (number? observed) (number? modeled))]
      {:target {:entity :resource :id (:id resource) :field :utilization}
       :observed observed :modeled modeled :unit :fraction
       :delta (- modeled observed)
       :relative-delta (when-not (zero? observed)
                         (/ (- modeled observed) observed))}))))

(defn accept-baseline!
  "Materialize, validate, solve, and persist a new immutable baseline and run."
  [root expected-revision]
  (let [manifest (study/read-manifest root)]
    (when (not= expected-revision (:revision manifest))
      (throw (ex-info "Study changed since it was loaded"
                      {:code :revision-conflict
                       :expected expected-revision
                       :actual (:revision manifest)})))
    (let [discovery-descriptor (study/active-artifact root :discovery)
          assumptions-descriptor (study/active-artifact root :assumptions)
          discovery (current-discovery root)
          assumptions (or (current-assumptions root) {:decisions []})
          model-value (materialize (:id manifest) discovery assumptions)
          model-descriptor
          (study/save-model! root model-value
                             (vec (remove nil?
                                          [(:id discovery-descriptor)
                                           (:id assumptions-descriptor)]))
                             expected-revision)
          result (runner/solve-model model-value {:view :full})
          run-data {:plimsoll.run/schema-version 1
                    :model (:id model-descriptor)
                    :model-sha256 (:sha256 model-descriptor)
                    :result result
                    :comparisons (observed-comparisons discovery result)}
          run-descriptor (study/save-edn-artifact!
                          root :run run-data [(:id model-descriptor)])]
      {:schemaVersion 1
       :valid true
       :model (:id model-descriptor)
       :modelPath (:path model-descriptor)
       :run (:id run-descriptor)
       :result result
       :comparisons (:comparisons run-data)
       :revision (:revision (study/read-manifest root))})))

(defn- range-bounds [range-value]
  (cond
    (and (map? range-value)
         (number? (:low range-value))
         (number? (:high range-value)))
    [(:low range-value) (:high range-value)]

    (and (vector? range-value)
         (= 2 (count range-value))
         (every? number? range-value))
    range-value

    :else nil))

(defn sensitivity-results
  "Solve analyst-supplied numeric low/high ranges locally and rank conclusions."
  [study-id discovery assumptions]
  (let [decisions (:decisions assumptions)]
    (->> decisions
         (keep-indexed
          (fn [index decision]
            (when-let [[low high] (range-bounds (:range decision))]
              (try
                (let [with-value
                      (fn [value]
                        (assoc assumptions :decisions
                               (assoc decisions index
                                      (assoc decision :value value))))
                      low-result (runner/solve-model
                                  (materialize study-id discovery
                                               (with-value low)))
                      high-result (runner/solve-model
                                   (materialize study-id discovery
                                                (with-value high)))
                      stability-change (not= (:stable low-result)
                                             (:stable high-result))
                      bottleneck-change
                      (not= (get-in low-result [:bottleneck :resource])
                            (get-in high-result [:bottleneck :resource]))
                      score (+ (if stability-change 100 0)
                               (if bottleneck-change 50 0))]
                  {:target (semantic-target (:target decision))
                   :range {:low low :high high}
                   :score score
                   :stabilityChanged stability-change
                   :bottleneckChanged bottleneck-change
                   :low {:stable (:stable low-result)
                         :bottleneck (:bottleneck low-result)
                         :classes (:classes low-result)}
                   :high {:stable (:stable high-result)
                          :bottleneck (:bottleneck high-result)
                          :classes (:classes high-result)}})
                (catch Exception _ nil)))))
         (sort-by (comp - :score))
         vec)))

(defn review-view [root]
  (let [manifest (study/read-manifest root)
        discovery (current-discovery root)
        evidence (current-evidence root)
        assumptions (current-assumptions root)
        proposals (active-data root :agent-proposals)
        sensitivity (when assumptions
                      (sensitivity-results (:id manifest)
                                           discovery assumptions))]
    {:schemaVersion 1
     :study (:id manifest)
     :revision (:revision manifest)
     :discovery discovery
     :evidence evidence
     :assumptions assumptions
     :agentProposals proposals
     :sensitivity sensitivity
     :readiness (readiness discovery assumptions)}))
