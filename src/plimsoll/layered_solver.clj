(ns plimsoll.layered-solver
  "Approximate fixed-point solver for schema-v3 layered queueing networks."
  (:require [plimsoll.model :as model]))

(defn- erlang-wait
  "M/M/m queue wait for an aggregate arrival stream. The utilization used in
  the delay equation is capped just below one so overloaded iterates remain
  finite and can feed back into closed-workload throughput."
  [arrival-rate mean-service servers kind]
  (cond
    (or (= :delay kind) (zero? arrival-rate) (zero? mean-service)) 0.0
    (= :infinite servers) 0.0
    :else
    (let [m (long servers)
          offered (* (double arrival-rate) (double mean-service))
          rho (min 0.999999999 (/ offered m))
          offered* (* rho m)
          terms (loop [k 1 term 1.0 values [1.0]]
                  (if (= k m)
                    values
                    (let [next (* term (/ offered* k))]
                      (recur (inc k) next (conj values next)))))
          last-term (if (= m 1) 1.0 (peek terms))
          m-term (* last-term (/ offered* m))
          tail (/ m-term (- 1.0 rho))
          p-wait (/ tail (+ (reduce + 0.0 terms) tail))]
      (/ (* p-wait mean-service) (* m (- 1.0 rho))))))

(defn- compile-model [m]
  (let [resources (into {} (map (juxt :id identity) (:resources m)))
        entries
        (into {}
              (for [task (:tasks m)
                    entry (:entries task)]
                [(:id entry)
                 {:id (:id entry)
                  :task (:id task)
                  :services
                  (vec
                   (for [activity (:activities entry)
                         :when (contains? activity :service-time)]
                     {:resource (or (:resource activity) (:host task))
                      :service-time (double (:service-time activity))}))
                  :calls
                  (vec
                   (for [activity (:activities entry)
                         :let [call (:call activity)]
                         :when call]
                     {:type (:type call)
                      :destination (:destination call)
                      :visits (double (:visits call 1.0))}))}]))
        tasks (into {}
                    (for [task (:tasks m)]
                      [(:id task)
                       {:id (:id task)
                        :multiplicity (:multiplicity task)
                        :entries (mapv :id (:entries task))}]))]
    {:resources resources :tasks tasks :entries entries :workloads (:workloads m)}))

(defn- add [m key value] (update m key (fnil + 0.0) (double value)))

(defn- workload-throughputs [workloads entry-responses]
  (into {}
        (for [workload workloads
              :let [response (double (get entry-responses (:entry workload) 0.0))]]
          [(:id workload)
           (if (= :open (:type workload))
             (double (:arrival-rate workload))
             (if (zero? (:customers workload))
               0.0
               (/ (double (:customers workload))
                  (+ (double (:think-time workload 0.0)) response))))])))

(defn- traffic-rates [entries workload throughput]
  (let [external {(:entry workload) (double throughput)}]
    (loop [rates external iteration 0]
      (let [next-rates
            (reduce
             (fn [result [entry-id entry]]
               (reduce (fn [nested {:keys [destination visits]}]
                         (add nested destination (* (get rates entry-id 0.0) visits)))
                       result (:calls entry)))
             external entries)]
        (if (or (= rates next-rates) (= iteration 1000))
          next-rates
          (recur next-rates (inc iteration)))))))

(defn- rates-by-workload [entries workloads workload-x]
  (into {}
        (for [workload workloads]
          [(:id workload)
           (traffic-rates entries workload (get workload-x (:id workload) 0.0))])))

(defn- aggregate-rates [entries rates-by-workload]
  (into {}
        (for [entry-id (keys entries)]
          [entry-id (reduce + 0.0 (map #(get % entry-id 0.0)
                                      (vals rates-by-workload)))])))

(defn- scale-closed [workloads workload-x factor]
  (into {}
        (for [workload workloads]
          [(:id workload)
           (* (get workload-x (:id workload) 0.0)
              (if (= :closed (:type workload)) factor 1.0))])))

(defn- capacity-factor [workloads rates-by-workload centers demand servers kind]
  (let [types (into {} (map (juxt :id :type) workloads))]
    (reduce
     min 1.0
     (for [[center-id center] centers
           :when (and (not= :delay (kind center))
                      (number? (servers center)))
           :let [work-by-workload
                 (into {}
                       (for [[workload-id rates] rates-by-workload]
                         [workload-id
                          (reduce + 0.0
                                  (for [[entry-id rate] rates]
                                    (* rate (demand center-id entry-id))))]))
                 open-work (reduce + 0.0
                                   (for [[workload-id work] work-by-workload
                                         :when (= :open (get types workload-id))] work))
                 closed-work (reduce + 0.0
                                     (for [[workload-id work] work-by-workload
                                           :when (= :closed (get types workload-id))] work))
                 capacity (servers center)
                 available (- (* 0.98 (double capacity)) open-work)]]
       (cond
         (zero? closed-work) 1.0
         (not (pos? available)) 0.0
         :else (min 1.0 (/ available closed-work)))))))

(defn- resource-state [resources entries entry-rates]
  (into {}
        (for [[resource-id resource] resources
              :let [{:keys [arrivals work]}
                    (reduce
                     (fn [totals [entry-id entry]]
                       (reduce
                        (fn [nested service]
                          (if (= resource-id (:resource service))
                            (-> nested
                                (update :arrivals + (get entry-rates entry-id 0.0))
                                (update :work + (* (get entry-rates entry-id 0.0)
                                                   (:service-time service))))
                            nested))
                        totals (:services entry)))
                     {:arrivals 0.0 :work 0.0} entries)
                    mean-service (if (pos? arrivals) (/ work arrivals) 0.0)
                    wait (erlang-wait arrivals mean-service (:servers resource)
                                      (:kind resource))]]
          [resource-id {:arrivals arrivals :work work :mean-service mean-service
                        :wait wait :resource resource}])))

(defn- entry-local-times [entries resource-state]
  (into {}
        (for [[entry-id entry] entries]
          [entry-id
           (reduce (fn [total {:keys [resource service-time]}]
                     (+ total service-time (get-in resource-state [resource :wait] 0.0)))
                   0.0 (:services entry))])))

(defn- entry-hold-times [entries local-times entry-responses]
  (into {}
        (for [[entry-id entry] entries]
          [entry-id
           (+ (get local-times entry-id 0.0)
              (reduce (fn [total {:keys [type destination visits]}]
                        (if (= :synchronous type)
                          (+ total (* visits (get entry-responses destination 0.0)))
                          total))
                      0.0 (:calls entry)))])))

(defn- task-state [tasks entry-rates hold-times]
  (into {}
        (for [[task-id task] tasks
              :let [entry-ids (:entries task)
                    arrivals (reduce + 0.0 (map #(get entry-rates % 0.0) entry-ids))
                    work (reduce + 0.0
                                 (map #(* (get entry-rates % 0.0)
                                          (get hold-times % 0.0)) entry-ids))
                    mean-hold (if (pos? arrivals) (/ work arrivals) 0.0)
                    wait (erlang-wait arrivals mean-hold (:multiplicity task) :queue)]]
          [task-id {:arrivals arrivals :work work :mean-hold mean-hold :wait wait
                    :task task}])))

(defn- entry-response-times [entries hold-times task-state entry-responses]
  (into {}
        (for [[entry-id entry] entries]
          [entry-id
           (+ (get hold-times entry-id 0.0)
              (get-in task-state [(:task entry) :wait] 0.0)
              (reduce (fn [total {:keys [type destination visits]}]
                        (if (= :forwarding type)
                          (+ total (* visits (get entry-responses destination 0.0)))
                          total))
                      0.0 (:calls entry)))])))

(defn- blend-map [old new damping]
  (into {} (for [[key value] new]
             [key (+ (* (- 1.0 damping) (get old key 0.0)) (* damping value))])))

(defn- relative-change [old new]
  (reduce max 0.0
          (for [[key value] new
                :let [previous (double (get old key 0.0))]]
            (/ (Math/abs (- (double value) previous))
               (max 1.0e-12 (Math/abs (double value)))))))

(defn- evaluate [compiled state]
  (let [{:keys [resources tasks entries workloads]} compiled
        raw-x (workload-throughputs workloads (:responses state))
        raw-by-workload (rates-by-workload entries workloads raw-x)
        resource-factor
        (capacity-factor
         workloads raw-by-workload resources
         (fn [resource-id entry-id]
           (reduce + 0.0
                   (for [service (:services (get entries entry-id))
                         :when (= resource-id (:resource service))]
                     (:service-time service))))
         :servers :kind)
        resource-capped-x (scale-closed workloads raw-x resource-factor)
        resource-capped-by-workload
        (rates-by-workload entries workloads resource-capped-x)
        resource-capped-rates (aggregate-rates entries resource-capped-by-workload)
        resources-before-task-cap (resource-state resources entries resource-capped-rates)
        local-before-task-cap (entry-local-times entries resources-before-task-cap)
        hold-before-task-cap (entry-hold-times entries local-before-task-cap (:responses state))
        task-factor
        (capacity-factor
         workloads resource-capped-by-workload tasks
         (fn [task-id entry-id]
           (if (= task-id (:task (get entries entry-id)))
             (get hold-before-task-cap entry-id 0.0) 0.0))
         :multiplicity (constantly :queue))
        workload-x (scale-closed workloads resource-capped-x task-factor)
        by-workload (rates-by-workload entries workloads workload-x)
        rates (aggregate-rates entries by-workload)
        resources* (resource-state resources entries rates)
        local-times (entry-local-times entries resources*)
        hold-times (entry-hold-times entries local-times (:responses state))
        tasks* (task-state tasks rates hold-times)
        responses (entry-response-times entries hold-times tasks* (:responses state))]
    {:rates rates :responses responses :workload-x workload-x
     :resources resources* :tasks tasks* :hold-times hold-times
     :capacity-factor (* resource-factor task-factor)}))

(defn solve
  "Solve a validated layered model with damped fixed-point decomposition.
  Options: `:tolerance`, `:max-iterations`, and `:damping`."
  ([model-value] (solve model-value {}))
  ([model-value {:keys [tolerance max-iterations damping]
                 :or {tolerance 1.0e-8 max-iterations 5000 damping 0.05}}]
   (let [prepared (model/prepare-model model-value)]
     (when-not (:valid? prepared)
       (throw (ex-info "Layered model is invalid" {:errors (:errors prepared)})))
     (let [m (:model prepared)]
       (when-not (= :layered (:model/type m))
         (throw (ex-info "Layered solver requires :model/type :layered" {})))
       (let [compiled (compile-model m)
             initial {:responses
                      (into {}
                            (for [[entry-id entry] (:entries compiled)]
                              [entry-id (reduce + 0.0 (map :service-time (:services entry)))]))}
             {:keys [state evaluation iterations error converged?]}
             (loop [iteration 1 state initial]
               (let [evaluation (evaluate compiled state)
                     error (relative-change (:responses state) (:responses evaluation))
                     next-state {:responses (blend-map (:responses state)
                                                       (:responses evaluation) damping)}]
                 (if (or (<= error tolerance) (= iteration max-iterations))
                   {:state next-state :evaluation (evaluate compiled next-state)
                    :iterations iteration :error error :converged? (<= error tolerance)}
                   (recur (inc iteration) next-state))))
             rates (:rates evaluation)
             responses (:responses evaluation)
             workload-x (:workload-x evaluation)
             resource-results
             (into {}
                   (for [[resource-id {:keys [arrivals work mean-service wait resource]}]
                         (:resources evaluation)
                         :let [servers (:servers resource)
                               residence (+ mean-service wait)
                               per-server (/ work (double servers))]]
                     [resource-id
                      {:id resource-id :kind (:kind resource) :servers servers
                       :arrival-rate arrivals :residence-time residence
                       :queue-length (* arrivals residence)
                       :utilization work :utilization-per-server per-server
                       :saturated? (and (not= :delay (:kind resource)) (>= per-server 1.0))
                       :classes {}}]))
             task-results
             (into {}
                   (for [[task-id {:keys [arrivals work mean-hold wait task]}] (:tasks evaluation)
                         :let [servers (:multiplicity task)
                               per-server (when-not (= :infinite servers)
                                            (/ work (double servers)))]]
                     [task-id
                      {:id task-id :kind :task :servers servers :arrival-rate arrivals
                       :residence-time (+ mean-hold wait)
                       :queue-length (* arrivals (+ mean-hold wait))
                       :utilization work :utilization-per-server per-server
                       :saturated? (and per-server (>= per-server 1.0))}]))
             stable? (and converged?
                          (not-any? :saturated? (vals resource-results))
                          (not-any? :saturated? (vals task-results)))]
         {:model (:id m)
          :method :layered-fixed-point
          :stable? stable?
          :approximate? true
          :converged? converged?
          :iterations iterations
          :max-relative-error error
          :classes
          (into {}
                (for [workload (:workloads compiled)
                      :let [throughput (get workload-x (:id workload) 0.0)
                            entry-response (get responses (:entry workload) 0.0)
                            response (if (and (= :closed (:type workload))
                                              (pos? throughput))
                                       (max entry-response
                                            (- (/ (double (:customers workload)) throughput)
                                               (double (:think-time workload 0.0))))
                                       entry-response)]]
                  [(:id workload)
                   {:type (:type workload) :throughput throughput
                    :response-time response :queue-length (* throughput response)}]))
          :entries
          (into {}
                (for [[entry-id entry] (:entries compiled)]
                  [entry-id {:id entry-id :task (:task entry)
                             :throughput (get rates entry-id 0.0)
                             :response-time (get responses entry-id 0.0)
                             :holding-time (get-in evaluation [:hold-times entry-id] 0.0)}]))
          :tasks task-results
          :nodes resource-results})))))
