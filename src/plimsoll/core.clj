(ns plimsoll.core
  "A small Clojure queueing-network library inspired by Neil Gunther's PDQ.

  Models are ordinary Clojure maps. `solve` returns maps with throughput,
  response time, queue length, utilization, and per-node details."
  (:require [clojure.string :as str]))

(def epsilon 1.0e-12)

(defn resource
  "Build a service resource.

  `servers` defaults to 1. `kind` is `:queue`, `:delay`, or `:msc`.
  Delay centers have no queueing delay. `:msc` denotes PDQ's closed
  multiserver FESC center."
  ([id] (resource id {}))
  ([id {:keys [servers kind] :or {servers 1 kind :queue} :as opts}]
   (merge {:id id :servers servers :kind kind} opts)))

(def create-node
  "PDQ-flavored alias for `resource`."
  resource)

(defn create-multi-node
  "Build a multi-server service resource."
  [servers id & [opts]]
  (resource id (merge {:servers servers} opts)))

(defn create-multiserver-closed
  "Build a PDQ MSC-style closed multiserver resource."
  [servers id & [opts]]
  (create-multi-node servers id (merge {:kind :msc} opts)))

(defn open-class
  "Build an open workload class.

  Each demand entry can be either a number, meaning service demand, or a map:
  `{:service-time 0.01 :visits 4}`. Demand is visits * service-time."
  [id arrival-rate demands]
  {:id id :type :open :arrival-rate arrival-rate
   :route (vec (keys demands)) :demands demands})

(def create-open
  "PDQ-flavored alias for `open-class`."
  open-class)

(defn closed-class
  "Build a closed workload class.

  Single-server and delay-center closed networks use MVA. Multi-server closed
  networks are reported as approximations."
  [id customers think-time demands]
  {:id id :type :closed
   :customers customers
   :think-time think-time
   :route (vec (keys demands))
   :demands demands})

(def create-closed
  "PDQ-flavored alias for `closed-class`."
  closed-class)

(defn model
  "Build a model from resources and workload classes."
  [id resources classes]
  {:plimsoll/schema-version 3
   :model/type :queueing
   :id id
   :resources (vec resources)
   :classes (vec classes)})

(defn init-model
  "Build an empty model or a model from resources and classes."
  ([id] {:plimsoll/schema-version 3 :model/type :queueing
         :id id :resources [] :classes []})
  ([id resources classes] (model id resources classes)))

(defn add-resource
  "Return `m` with `r` appended to its resources."
  [m r]
  (update m :resources (fnil conj []) r))

(defn add-class
  "Return `m` with workload class `c` appended."
  [m c]
  (update m :classes (fnil conj []) c))

(defn- update-class
  [m class-id f]
  (update m :classes
          (fn [classes]
            (mapv (fn [c] (if (= class-id (:id c)) (f c) c)) classes))))

(defn- assoc-demand-and-route [class resource-id value]
  (cond-> (assoc-in class [:demands resource-id] value)
    (not (some #{resource-id} (:route class))) (update :route (fnil conj []) resource-id)))

(defn set-demand
  "Return `m` with a service demand assigned to `resource-id` for `class-id`."
  [m resource-id class-id service-demand]
  (update-class m class-id
                #(assoc-demand-and-route % resource-id service-demand)))

(defn set-visits
  "Return `m` with visit count and service time assigned to a class/resource."
  [m resource-id class-id visits service-time]
  (update-class m class-id
                #(assoc-demand-and-route % resource-id
                                         {:visits visits :service-time service-time})))

(defn- positive?* [x]
  (and (number? x) (pos? x)))

(defn- demand
  [entry]
  (cond
    (number? entry) entry
    (map? entry) (* (double (:visits entry 1.0))
                    (double (:service-time entry)))
    :else (throw (ex-info "Demand entries must be numbers or maps"
                          {:entry entry}))))

(defn- service-time
  [entry]
  (cond
    (number? entry) entry
    (map? entry) (double (:service-time entry))
    :else (throw (ex-info "Demand entries must be numbers or maps"
                          {:entry entry}))))

(defn- visits
  [entry]
  (if (map? entry) (double (:visits entry 1.0)) 1.0))

(defn- resources-by-id [m]
  (into {} (map (juxt :id identity) (:resources m))))

(defn- class-demand
  [class resource-id]
  (some-> (get-in class [:demands resource-id]) demand double))

(defn- class-service-time
  [class resource-id]
  (some-> (get-in class [:demands resource-id]) service-time double))

(defn- class-visits
  [class resource-id]
  (some-> (get-in class [:demands resource-id]) visits double))

(defn- validate-model!
  [m]
  (let [resource-ids (set (map :id (:resources m)))]
    (when (empty? (:resources m))
      (throw (ex-info "Model must contain at least one resource" {:model m})))
    (when (empty? (:classes m))
      (throw (ex-info "Model must contain at least one workload class" {:model m})))
    (doseq [r (:resources m)]
      (when-not (positive?* (:servers r))
        (throw (ex-info "Resource servers must be positive" {:resource r}))))
    (doseq [c (:classes m)
            rid (keys (:demands c))]
      (when-not (contains? resource-ids rid)
        (throw (ex-info "Demand references an unknown resource"
                        {:class (:id c) :resource rid}))))
    m))

(defn- erlang-c
  [servers traffic]
  (let [m (long servers)
        a (double traffic)
        rho (/ a m)]
    (cond
      (not (pos? a)) 0.0
      (>= rho 1.0) Double/POSITIVE_INFINITY
      :else
      (let [erlang-b (reduce (fn [b n]
                               (/ (* a b) (+ n (* a b))))
                             1.0
                             (range 1 (inc m)))]
        (/ erlang-b (+ (- 1.0 rho) (* rho erlang-b)))))))

(defn- solve-open-node
  [classes resource]
  (let [rid (:id resource)
        arrivals (for [c classes
                       :let [entry (get-in c [:demands rid])]
                       :when entry]
                   {:class c
                    :visits (class-visits c rid)
                    :service-time (class-service-time c rid)
                    :arrival-rate (:arrival-rate c)})
        visit-rate (reduce + (map #(* (:arrival-rate %) (:visits %)) arrivals))
        utilization-total (reduce + (map #(* (:arrival-rate %)
                                             (:visits %)
                                             (:service-time %))
                                       arrivals))
        servers (double (:servers resource))
        rho (if (pos? servers) (/ utilization-total servers) 0.0)
        avg-service (if (pos? visit-rate) (/ utilization-total visit-rate) 0.0)
        multiclass? (> (count arrivals) 1)
        common-wait (cond
                      (= :delay (:kind resource)) 0.0
                      (>= rho 1.0) Double/POSITIVE_INFINITY
                      (= 1.0 servers) (/ (* rho avg-service) (- 1.0 rho))
                      :else (let [c (erlang-c servers (* visit-rate avg-service))]
                              (/ c (- (* servers (/ 1.0 avg-service)) visit-rate))))
        class-metrics (into {}
                            (for [{:keys [class visits service-time]} arrivals
                                  :let [service-demand (* visits service-time)
                                        residence (cond
                                                    (= :delay (:kind resource))
                                                    service-demand

                                                    (>= rho 1.0)
                                                    Double/POSITIVE_INFINITY

                                                    (and multiclass? (= 1.0 servers))
                                                    (/ service-demand (- 1.0 rho))

                                                    :else
                                                    (* visits (+ service-time common-wait)))]]
                              [(:id class)
                               {:service-demand service-demand
                                :residence-time residence
                                :queue-length (* (:arrival-rate class) residence)
                                :utilization (* (:arrival-rate class)
                                                visits
                                                service-time)}]))]
    (let [queue-length (reduce + (map :queue-length (vals class-metrics)))]
      {:id rid
       :kind (:kind resource)
       :servers (:servers resource)
       :arrival-rate visit-rate
       :residence-time (if (pos? visit-rate) (/ queue-length visit-rate) 0.0)
       :utilization utilization-total
       :utilization-per-server rho
       :saturated? (and (not= :delay (:kind resource)) (>= rho 1.0))
       :queue-length queue-length
       :classes class-metrics})))

(defn- solve-open
  [m]
  (let [classes (:classes m)
        node-results (map #(solve-open-node classes %) (:resources m))
        nodes (into {} (map (juxt :id identity) node-results))
        class-results
        (into {}
              (for [c classes
                    :let [cid (:id c)
                          node-ms (keep #(get-in % [:classes cid]) node-results)
                          response (reduce + (map :residence-time node-ms))
                          throughput (:arrival-rate c)]]
                [cid {:type :open
                      :arrival-rate (:arrival-rate c)
                      :throughput throughput
                      :response-time response
                      :queue-length (* throughput response)}]))]
    {:model (:id m)
     :method :open-queueing-network
     :stable? (not-any? :saturated? node-results)
     :classes class-results
     :nodes nodes}))

(defn- closed-node-residence
  [resource demand previous-q]
  (cond
    (= :delay (:kind resource)) demand
    (= :msc (:kind resource)) (* demand (+ 1.0 (/ previous-q
                                                   (double (:servers resource)))))
    (= 1 (:servers resource)) (* demand (+ 1.0 previous-q))
    :else (* demand (+ 1.0 (/ previous-q (double (:servers resource)))))))

(defn- msc-throughput-capacity
  [population servers demand]
  (if (<= population servers)
    (/ (double population) demand)
    (/ (double servers) demand)))

(defn- solve-closed-single-msc
  [m c r]
  (let [rid (:id r)
        demand (class-demand c rid)
        customers (long (:customers c))
        think-time (double (:think-time c 0.0))
        servers (long (:servers r))]
    (when-not demand
      (throw (ex-info "MSC class must have demand at the MSC resource"
                      {:class (:id c) :resource rid})))
    (if (zero? think-time)
      (let [throughput (/ (double (min customers servers)) demand)
            response (/ (double customers) throughput)
            queue-length (double customers)
            utilization (* throughput demand)]
        {:model (:id m)
         :method :closed-single-msc-fesc
         :stable? true
         :approximate? false
         :classes {(:id c) {:type :closed
                            :customers customers
                            :think-time think-time
                            :throughput throughput
                            :response-time response
                            :queue-length queue-length}}
         :nodes {rid {:id rid
                      :kind (:kind r)
                      :servers servers
                      :residence-time response
                      :queue-length queue-length
                      :utilization utilization
                      :utilization-per-server (/ utilization (double servers))
                      :classes {(:id c) {:service-demand demand
                                         :residence-time response
                                         :queue-length queue-length
                                         :utilization utilization}}}}})
      (loop [n 1
           pq {0 {0 1.0}}
           last-step nil]
      (if (> n customers)
        {:model (:id m)
         :method :closed-single-msc-fesc
         :stable? true
         :approximate? false
         :classes {(:id c) {:type :closed
                            :customers customers
                            :think-time think-time
                            :throughput (:throughput last-step)
                            :response-time (:response-time last-step)
                            :queue-length (:queue-length last-step)}}
         :nodes {rid {:id rid
                      :kind (:kind r)
                      :servers servers
                      :residence-time (:response-time last-step)
                      :queue-length (:queue-length last-step)
                      :utilization (:utilization last-step)
                      :utilization-per-server (/ (:utilization last-step)
                                                 (double servers))
                      :classes {(:id c) {:service-demand demand
                                         :residence-time (:response-time last-step)
                                         :queue-length (:queue-length last-step)
                                         :utilization (:utilization last-step)}}}}}
        (let [response (reduce +
                               (for [j (range 1 (inc n))
                                     :let [xj (msc-throughput-capacity j servers demand)]]
                                 (* (/ (double j) xj)
                                    (get-in pq [(dec n) (dec j)] 0.0))))
              throughput (/ (double n) (+ think-time response))
              queue-length (* throughput response)
              pq-n-without-zero
              (into {}
                    (for [j (range 1 (inc n))
                          :let [xj (msc-throughput-capacity j servers demand)]]
                      [j (* (/ throughput xj)
                            (get-in pq [(dec n) (dec j)] 0.0))]))
              p0 (- 1.0 (reduce + (vals pq-n-without-zero)))
              step {:throughput throughput
                    :response-time response
                    :queue-length queue-length
                    :utilization (* throughput demand)}]
          (recur (inc n) (assoc pq n (assoc pq-n-without-zero 0 p0)) step)))))))

(defn- population-vectors
  [limits]
  (reduce (fn [states limit]
            (for [state states
                  n (range (inc limit))]
              (conj state n)))
          [[]]
          limits))

(defn- predecessor-state
  [state class-index]
  (when (pos? (nth state class-index))
    (update state class-index dec)))

(defn- closed-node-residence-for-class
  [resource demand previous-node-q]
  (closed-node-residence resource demand previous-node-q))

(defn- closed-step
  ([resources classes demands-by-class state previous-results]
   (closed-step resources classes demands-by-class state previous-results {}))
  ([resources classes demands-by-class state previous-results background-node-q]
  (let [class-ids (mapv :id classes)
        totals-at-node (fn [result rid]
                         (+ (get background-node-q rid 0.0)
                            (reduce + (map #(get-in result [:nodes rid :classes % :queue-length] 0.0)
                                           class-ids))))
        class-results
        (into {}
              (keep-indexed
               (fn [class-index c]
                 (when-let [pred (predecessor-state state class-index)]
                   (let [previous (get previous-results pred)
                         cid (:id c)
                         demands (get demands-by-class cid)
                         residences
                         (into {}
                               (for [r resources
                                     :let [rid (:id r)
                                           d (get demands rid)]
                                     :when d]
                                 [rid (closed-node-residence-for-class
                                       r d (totals-at-node previous rid))]))
                         response (reduce + (vals residences))
                         throughput (/ (nth state class-index)
                                       (+ (double (:think-time c 0.0)) response))
                         queue-lengths (into {} (for [[rid residence] residences]
                                                  [rid (* throughput residence)]))]
                     [cid {:type :closed
                           :customers (nth state class-index)
                           :think-time (double (:think-time c 0.0))
                           :throughput throughput
                           :response-time response
                           :queue-length (reduce + (vals queue-lengths))
                           :nodes (into {}
                                        (for [[rid residence] residences]
                                          [rid {:service-demand (get demands rid)
                                                :residence-time residence
                                                :queue-length (get queue-lengths rid)
                                                :utilization (* throughput (get demands rid))}]))}])))
               classes))]
    {:classes class-results
     :nodes (into {}
                  (for [r resources
                        :let [rid (:id r)
                              class-node-results
                              (into {}
                                    (keep (fn [[cid c]]
                                            (when-let [n (get-in c [:nodes rid])]
                                              [cid n]))
                                          class-results))
                              queue-length (reduce + (map :queue-length
                                                          (vals class-node-results)))
                              utilization (reduce + (map :utilization
                                                         (vals class-node-results)))]]
                    [rid {:id rid
                          :kind (:kind r)
                          :servers (:servers r)
                          :residence-time (reduce + (map :residence-time
                                                         (vals class-node-results)))
                          :queue-length queue-length
                          :utilization utilization
                          :utilization-per-server (/ utilization
                                                     (double (:servers r)))
                          :classes class-node-results}]))})))

(defn- solve-closed-mva
  ([m] (solve-closed-mva m {}))
  ([m {:keys [method background-node-q approximate?]
       :or {method :closed-multiclass-mva
            background-node-q {}
            approximate? false}}]
  (let [resources (:resources m)
        classes (:classes m)
        limits (mapv #(long (:customers %)) classes)
        states (sort-by #(reduce + %) (population-vectors limits))
        zero-state (vec (repeat (count classes) 0))
        demands-by-class (into {}
                               (for [c classes]
                                 [(:id c)
                                  (into {}
                                        (for [r resources
                                              :let [d (class-demand c (:id r))]
                                              :when d]
                                          [(:id r) d]))]))
        approximate? (or approximate? (some #(> (:servers %) 1) resources))
        initial {:classes {}
                 :nodes (into {} (for [r resources]
                                   [(:id r) {:id (:id r)
                                             :kind (:kind r)
                                             :servers (:servers r)
                                             :residence-time 0.0
                                             :queue-length 0.0
                                             :utilization 0.0
                                             :utilization-per-server 0.0
                                             :classes {}}]))}
        results (reduce (fn [acc state]
                          (if (= zero-state state)
                            (assoc acc state initial)
                            (assoc acc state
                                   (closed-step resources classes demands-by-class
                                                state acc background-node-q))))
                        {}
                        states)
        final (get results limits)
        class-results (into {}
                            (for [[cid c] (:classes final)]
                              [cid (dissoc c :nodes)]))]
    {:model (:id m)
     :method (if approximate? (keyword (str (name method) "-approx")) method)
     :stable? true
     :approximate? (boolean approximate?)
     :classes class-results
     :nodes (:nodes final)})))

(defn- solve-closed
  [m]
  (let [classes (:classes m)
        resources (:resources m)
        msc-resources (filterv #(= :msc (:kind %)) resources)]
    (cond
      (and (= 1 (count classes))
           (= 1 (count resources))
           (= 1 (count msc-resources)))
      (solve-closed-single-msc m (first classes) (first resources))

      (seq msc-resources)
      (throw (ex-info "Exact MSC support currently matches PDQ 7 FESC scope: one closed class and one MSC node"
                      {:classes (mapv :id classes)
                       :resources (mapv :id resources)
                       :msc-resources (mapv :id msc-resources)}))

      :else
      (solve-closed-mva m))))

(defn- solve-mixed
  [m]
  (let [open-classes (filterv #(= :open (:type %)) (:classes m))
        closed-classes (filterv #(= :closed (:type %)) (:classes m))
        open-solution (solve-open (assoc m :classes open-classes))
        background-node-q (into {} (for [[rid n] (:nodes open-solution)]
                                     [rid (:queue-length n)]))
        closed-solution (solve-closed-mva
                         (assoc m :classes closed-classes)
                         {:method :mixed-open-closed-mva
                          :background-node-q background-node-q
                          :approximate? true})
        nodes (into {}
                    (for [r (:resources m)
                          :let [rid (:id r)
                                open-node (get-in open-solution [:nodes rid])
                                closed-node (get-in closed-solution [:nodes rid])
                                utilization (+ (or (:utilization open-node) 0.0)
                                               (or (:utilization closed-node) 0.0))
                                queue-length (+ (or (:queue-length open-node) 0.0)
                                                (or (:queue-length closed-node) 0.0))]]
                      [rid {:id rid
                            :kind (:kind r)
                            :servers (:servers r)
                            :residence-time (+ (or (:residence-time open-node) 0.0)
                                               (or (:residence-time closed-node) 0.0))
                            :queue-length queue-length
                            :utilization utilization
                            :utilization-per-server (/ utilization
                                                       (double (:servers r)))
                            :classes (merge (:classes open-node)
                                            (:classes closed-node))}]))]
    {:model (:id m)
     :method :mixed-open-closed-mva-approx
     :stable? (and (:stable? open-solution)
                   (not-any? #(>= (:utilization-per-server %) 1.0)
                             (vals nodes)))
     :approximate? true
     :classes (merge (:classes open-solution)
                     (:classes closed-solution))
     :nodes nodes}))

(defn solve
  "Solve an ordinary or schema-v3 layered queueing model."
  [m]
  (if (= :layered (:model/type m))
    ((requiring-resolve 'plimsoll.layered-solver/solve) m)
    (let [m (validate-model! m)
          types (set (map :type (:classes m)))]
      (case types
        #{:open} (solve-open m)
        #{:closed} (solve-closed m)
        #{:open :closed} (solve-mixed m)
        (throw (ex-info "Unsupported workload type combination"
                        {:types types}))))))

(defn simulate
  "Run a time-varying discrete-event simulation of a supported model."
  ([m] ((requiring-resolve 'plimsoll.simulation/simulate) m))
  ([m options] ((requiring-resolve 'plimsoll.simulation/simulate) m options)))

(defn get-thruput
  "Return throughput for a workload class in a solved model."
  [solution class-id]
  (get-in solution [:classes class-id :throughput]))

(def get-throughput get-thruput)

(defn get-response
  "Return total response time for a workload class in a solved model."
  [solution class-id]
  (get-in solution [:classes class-id :response-time]))

(def get-response-time get-response)

(defn get-residence-time
  "Return residence time for a node, optionally scoped to a workload class."
  ([solution resource-id]
   (get-in solution [:nodes resource-id :residence-time]))
  ([solution resource-id class-id]
   (get-in solution [:nodes resource-id :classes class-id :residence-time])))

(defn get-utilization
  "Return utilization for a node, optionally scoped to a workload class."
  ([solution resource-id]
   (get-in solution [:nodes resource-id :utilization]))
  ([solution resource-id class-id]
   (get-in solution [:nodes resource-id :classes class-id :utilization])))

(defn get-queue-length
  "Return queue length for a class, node, or node/class pair.

  With two arguments, class ids are preferred over node ids if both exist."
  ([solution id]
   (or (get-in solution [:classes id :queue-length])
       (get-in solution [:nodes id :queue-length])))
  ([solution resource-id class-id]
   (get-in solution [:nodes resource-id :classes class-id :queue-length])))

(defn get-nodes-count [solution]
  (count (:nodes solution)))

(defn get-streams-count [solution]
  (count (:classes solution)))

(defn bottleneck
  "Return the resource with the highest total service demand for a class."
  [m class-id]
  (let [c (some #(when (= class-id (:id %)) %) (:classes m))]
    (when-not c
      (throw (ex-info "Unknown class" {:class class-id})))
    (first
     (sort-by (comp - :service-demand)
              (for [r (:resources m)
                    :let [d (class-demand c (:id r))]
                    :when d]
                {:resource (:id r)
                 :service-demand d})))))

(defn closed-bounds
  "Return simple asymptotic bounds for closed classes.

  For each closed class, throughput is bounded by the smaller of the terminal
  bound N/(Z + total demand) and the bottleneck bound 1 / max demand."
  [m]
  (into {}
        (for [c (:classes m)
              :when (= :closed (:type c))
              :let [demands (keep #(class-demand c (:id %)) (:resources m))
                    total-demand (reduce + demands)
                    max-demand (apply max demands)
                    customers (double (:customers c))
                    think-time (double (:think-time c 0.0))
                    terminal-bound (/ customers (+ think-time total-demand))
                    bottleneck-bound (/ 1.0 max-demand)]]
          [(:id c)
           {:terminal-throughput-bound terminal-bound
            :bottleneck-throughput-bound bottleneck-bound
            :throughput-upper-bound (min terminal-bound bottleneck-bound)
            :minimum-response-time total-demand
            :bottleneck (:resource (bottleneck m (:id c)))}])))

(defn- fmt [x]
  (cond
    (nil? x) ""
    (Double/isInfinite (double x)) "Inf"
    :else (format "%.6g" (double x))))

(defn report
  "Render a compact text report for a solved model."
  [solution]
  (let [line (fn [& xs] (str/join "  " xs))]
    (str/join
     "\n"
     (concat
      [(str "Model: " (:model solution))
       (str "Method: " (name (:method solution)))
       (str "Stable: " (:stable? solution))
       ""
       (line "Class" "Type" "X" "R" "Q")]
      (for [[cid c] (:classes solution)]
        (line (name cid)
              (name (:type c))
              (fmt (:throughput c))
              (fmt (:response-time c))
              (fmt (:queue-length c))))
      [""
       (line "Node" "Servers" "Util" "Util/Srv" "R" "Q")]
      (for [[rid n] (:nodes solution)]
        (line (name rid)
              (str (:servers n))
              (fmt (:utilization n))
              (fmt (:utilization-per-server n))
              (fmt (:residence-time n))
              (fmt (:queue-length n))))))))
