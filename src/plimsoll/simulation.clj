(ns plimsoll.simulation
  "Time-varying, reproducible discrete-event queueing simulation."
  (:require [plimsoll.curve :as curve]
            [plimsoll.distribution :as distribution]
            [plimsoll.layered-simulation :as layered]
            [plimsoll.model :as model]
            [plimsoll.random :as random]
            [plimsoll.timeline :as timeline])
  (:import [java.util Comparator PriorityQueue]
           [org.apache.commons.rng.sampling.distribution ZigguratSampler$Exponential]))

(def engine-version "1")
(def ^:private empty-queue clojure.lang.PersistentQueue/EMPTY)

(defn- demand-service-time [entry]
  (double (if (map? entry) (:service-time entry) entry)))

(defn- demand-visits [entry]
  (double (if (map? entry) (:visits entry 1.0) 1.0)))

(defn- duration-default [mean]
  (if (zero? (double mean))
    {:distribution :deterministic :value 0.0}
    {:distribution :exponential :mean (double mean)}))

(defn- compile-model [m]
  {:resources
   (into {}
         (for [resource (:resources m)]
           [(:id resource)
            {:id (:id resource)
             :kind (:kind resource :queue)
             :servers (curve/compile
                       (get-in resource [:simulation :servers]
                               (:servers resource 1)))}]))
   :classes
   (into {}
         (for [class (:classes m)]
           (let [class-simulation (:simulation class)
                 demands
                 (into {}
                       (for [[resource-id entry] (:demands class)]
                         (let [entry-simulation (when (map? entry) (:simulation entry))
                               service-time (demand-service-time entry)]
                           [resource-id
                            {:visits (curve/compile
                                      (get entry-simulation :visits (demand-visits entry)))
                             :service-time
                             (distribution/compile-distribution
                              (get entry-simulation :service-time
                                   (duration-default service-time))
                              :duration)}])))]
             [(:id class)
              {:id (:id class)
               :type (:type class)
               :route (:route class)
               :demands demands
               :interarrival
               (when (= :open (:type class))
                 (distribution/compile-distribution
                  (get class-simulation :interarrival
                       {:distribution :exponential :rate (:arrival-rate class)})
                  :interarrival))
               :customers
               (when (= :closed (:type class))
                 (curve/compile (get class-simulation :customers (:customers class))))
               :think-time
               (when (= :closed (:type class))
                 (distribution/compile-distribution
                  (get class-simulation :think-time
                       (duration-default (:think-time class 0.0)))
                  :duration))
               :sla (when-let [sla (get class-simulation :response-time-sla
                                         (:response-time-sla class))]
                      (curve/compile sla))}])))} )

(defn- event-comparator []
  (reify Comparator
    (compare [_ a b]
      (let [time-comparison (Double/compare (double (:time a)) (double (:time b)))]
        (if (zero? time-comparison)
          (let [priority-comparison (compare (:priority a) (:priority b))]
            (if (zero? priority-comparison)
              (compare (:sequence a) (:sequence b))
              priority-comparison))
          time-comparison)))))

(defn- new-accumulator []
  {:class-pop-time {}
   :class-completions {}
   :class-response-sum {}
   :class-sla-sum {}
   :node-queue-time {}
   :node-busy-time {}
   :node-capacity-time {}
   :node-arrivals {}
   :node-completions {}
   :node-residence-sum {}
   :node-class-queue-time {}
   :node-class-busy-time {}
   :node-class-arrivals {}
   :node-class-completions {}
   :node-class-residence-sum {}})

(defn- add-number [m path value]
  (update-in m path (fnil + 0.0) (double value)))

(defn- station-class-count [station class-id]
  (+ (long (get-in station [:busy-by-class class-id] 0))
     (long (get-in station [:queued-by-class class-id] 0))))

(defn- integrate-state [acc stations class-ids dt]
  (if-not (pos? dt)
    acc
    (reduce
     (fn [result [resource-id station]]
       (let [busy (:busy station)
             queued (count (:queue station))
             capacity (:capacity station)
             result (-> result
                        (add-number [:node-queue-time resource-id] (* dt (+ busy queued)))
                        (add-number [:node-busy-time resource-id] (* dt busy))
                        (add-number [:node-capacity-time resource-id] (* dt capacity)))]
         (reduce
          (fn [nested class-id]
            (let [population (station-class-count station class-id)
                  class-busy (get-in station [:busy-by-class class-id] 0)]
              (-> nested
                  (add-number [:class-pop-time class-id] (* dt population))
                  (add-number [:node-class-queue-time resource-id class-id]
                              (* dt population))
                  (add-number [:node-class-busy-time resource-id class-id]
                              (* dt class-busy)))))
          result class-ids)))
     acc @stations)))

(defn- metric-map [acc width resources classes include-node-classes?]
  (let [class-results
        (into {}
              (for [[class-id _] classes
                    :let [completions (double (get-in acc [:class-completions class-id] 0.0))
                          response-sum (get-in acc [:class-response-sum class-id] 0.0)
                          sla-sum (get-in acc [:class-sla-sum class-id] 0.0)
                          response (when (pos? completions) (/ response-sum completions))
                          sla (when (and (pos? completions) (pos? sla-sum))
                                (/ sla-sum completions))]]
                [class-id
                 {:throughput (/ completions width)
                  :response-time response
                  :queue-length (/ (get-in acc [:class-pop-time class-id] 0.0) width)
                  :response-time-sla sla
                  :sla-met (when (and response sla) (<= response sla))}]))
        node-results
        (into {}
              (for [[resource-id _] resources
                    :let [completions (double (get-in acc [:node-completions resource-id] 0.0))
                          busy-time (get-in acc [:node-busy-time resource-id] 0.0)
                          capacity-time (get-in acc [:node-capacity-time resource-id] 0.0)
                          node
                          {:arrival-rate (/ (get-in acc [:node-arrivals resource-id] 0.0) width)
                           :residence-time (when (pos? completions)
                                             (/ (get-in acc [:node-residence-sum resource-id] 0.0)
                                                completions))
                           :queue-length (/ (get-in acc [:node-queue-time resource-id] 0.0) width)
                           :utilization (/ busy-time width)
                           :utilization-per-server (when (pos? capacity-time)
                                                     (/ busy-time capacity-time))}
                          node (if include-node-classes?
                                 (assoc node :classes
                                        (into {}
                                              (for [[class-id _] classes
                                                    :let [n (double (get-in acc [:node-class-completions resource-id class-id] 0.0))]]
                                                [class-id
                                                 {:arrival-rate (/ (get-in acc [:node-class-arrivals resource-id class-id] 0.0) width)
                                                  :residence-time (when (pos? n)
                                                                    (/ (get-in acc [:node-class-residence-sum resource-id class-id] 0.0) n))
                                                  :queue-length (/ (get-in acc [:node-class-queue-time resource-id class-id] 0.0) width)
                                                  :utilization (/ (get-in acc [:node-class-busy-time resource-id class-id] 0.0) width)}])))
                                 node)]]
                [resource-id node]))]
    {:classes class-results :nodes node-results}))

(defn- simpson [f a b]
  (let [c (/ (+ a b) 2.0)]
    (* (/ (- b a) 6.0) (+ (f a) (* 4.0 (f c)) (f b)))))

(defn- adaptive-integral [f a b tolerance]
  (letfn [(step [left right whole epsilon depth]
            (let [middle (/ (+ left right) 2.0)
                  l (simpson f left middle)
                  r (simpson f middle right)
                  delta (- (+ l r) whole)]
              (if (or (zero? depth) (<= (Math/abs delta) (* 15.0 epsilon)))
                (+ l r (/ delta 15.0))
                (+ (step left middle l (/ epsilon 2.0) (dec depth))
                   (step middle right r (/ epsilon 2.0) (dec depth))))))]
    (if (= a b) 0.0 (step a b (simpson f a b) tolerance 18))))

(defn- next-exponential-arrival [compiled sampler-set now horizon time-value path]
  (let [target (.sample ^ZigguratSampler$Exponential (:exponential sampler-set))
        rate #(try
                (distribution/rate-at compiled (time-value %))
                (catch Exception error
                  (throw (ex-info "Invalid runtime interarrival parameter"
                                  (merge {:code :invalid-runtime-value
                                          :path path :time (double %)}
                                         (ex-data error))
                                  error))))
        hazard #(adaptive-integral rate now % 1.0e-9)
        total (hazard horizon)]
    (when (>= total target)
      (loop [low now high horizon iteration 0]
        (if (= iteration 64)
          high
          (let [middle (/ (+ low high) 2.0)]
            (if (< (hazard middle) target)
              (recur middle high (inc iteration))
              (recur low middle (inc iteration)))))))))

(defn simulate
  "Run one supported simulation. Overrides may include run settings, callbacks,
  and `:view` (`:summary` or `:full`)."
  ([model-value] (simulate model-value {}))
  ([model-value overrides]
   (if (= :layered (:model/type model-value))
     (layered/simulate model-value overrides)
     (let [prepared (model/prepare-model model-value)]
     (when-not (:valid? prepared)
       (throw (ex-info "Simulation model is invalid" {:errors (:errors prepared)})))
     (let [m (:model prepared)
           duration (double (or (:duration overrides) (:duration m)
                                (throw (ex-info "Simulation requires :duration" {:code :missing-duration}))))
           sample-period (double (or (:sample-period overrides) (:sample-period m)
                                     (throw (ex-info "Simulation requires :sample-period" {:code :missing-sample-period}))))
           warm-up (double (or (:warm-up overrides) (:warm-up m) 0.0))
           timeline-value
           (timeline/timeline
            {:start-time (if (contains? overrides :start-time)
                           (:start-time overrides) (:start-time m))
             :display-time-zone (if (contains? overrides :display-time-zone)
                                  (:display-time-zone overrides) (:display-time-zone m))
             :time-unit (if (contains? overrides :time-unit)
                          (:time-unit overrides) (:time-unit m))})
           seed (random/normalize-seed (or (:seed overrides) (:seed m) (random/generate-seed)))
           _ (when-not (and (pos? duration) (pos? sample-period) (<= sample-period duration)
                            (not (neg? warm-up)))
               (throw (ex-info "Invalid simulation run settings"
                               {:duration duration :sample-period sample-period :warm-up warm-up})))
           compiled (compile-model m)
           resources (:resources compiled)
           classes (:classes compiled)
           class-ids (vec (keys classes))
           rng (random/provider seed)
           sampler-set (distribution/samplers rng)
           events (PriorityQueue. 128 (event-comparator))
           sequence-number (atom 0)
           job-number (atom 0)
           start-time (- warm-up)
           time-value #(max 0.0 (double %))
           stations (atom
                     (into {}
                           (for [[resource-id resource] resources]
                             [resource-id
                              {:id resource-id :kind (:kind resource)
                               :capacity (long (curve/eval-at (:servers resource) 0.0))
                               :busy 0 :busy-by-class {} :queued-by-class {}
                               :queue empty-queue}])))
           closed-state (atom
                         (into {}
                               (for [[class-id class] classes :when (= :closed (:type class))]
                                 [class-id {:live 0 :retire 0}])))
           stats (atom {:bucket-start 0.0 :bucket (new-accumulator)
                        :total (new-accumulator) :series []})
           current-time (atom start-time)
           event-count (atom 0)
           include-node-classes? (= :full (:view overrides :summary))
           cancelled? (or (:cancelled? overrides) (constantly false))
           progress (or (:progress overrides) (constantly nil))
           max-events (long (or (:max-events overrides) Long/MAX_VALUE))
           wall-start (System/nanoTime)
           max-wall-time-ms (:max-wall-time-ms overrides)
           deadline-nanos (if max-wall-time-ms
                            (+ wall-start (long (* 1.0e6 (double max-wall-time-ms))))
                            Long/MAX_VALUE)]
       (letfn [(runtime-curve! [compiled-curve time path]
                 (try
                   (curve/eval-at compiled-curve (time-value time))
                   (catch Exception error
                     (throw (ex-info "Invalid runtime curve value"
                                     (merge {:code :invalid-runtime-value
                                             :path path :time (double time)}
                                            (ex-data error))
                                     error)))))
               (runtime-sample! [compiled-distribution time path]
                 (try
                   (distribution/sample compiled-distribution sampler-set rng
                                        (time-value time))
                   (catch Exception error
                     (throw (ex-info "Invalid runtime distribution parameter"
                                     (merge {:code :invalid-runtime-value
                                             :path path :time (double time)}
                                            (ex-data error))
                                     error)))))
               (schedule! [time priority type data]
                 (when (and (Double/isFinite (double time)) (<= (double time) duration))
                   (.add events (merge {:time (double time) :priority priority :type type
                                        :sequence (swap! sequence-number inc)} data))))
               (record! [path value]
                 (when (>= @current-time 0.0)
                   (swap! stats (fn [s]
                                  (-> s
                                      (update :bucket add-number path value)
                                      (update :total add-number path value))))))
               (advance! [time]
                 (let [from @current-time
                       to (double time)
                       recorded-from (max 0.0 from)
                       recorded-to (max 0.0 to)
                       dt (- recorded-to recorded-from)]
                   (when (pos? dt)
                     (swap! stats (fn [s]
                                    (-> s
                                        (update :bucket integrate-state stations class-ids dt)
                                        (update :total integrate-state stations class-ids dt)))))
                   (reset! current-time to)))
               (finish-bucket! [time]
                 (when (pos? time)
                   (let [{:keys [bucket-start bucket]} @stats
                         width (- time bucket-start)
                         values (metric-map bucket width resources classes include-node-classes?)]
                     (swap! stats (fn [s]
                                    (-> s
                                        (update :series conj (assoc values :start bucket-start :end time))
                                        (assoc :bucket-start time :bucket (new-accumulator)))))
                     (progress {:time time :duration duration :fraction (/ time duration)}))))
               (class-sla [class time]
                 (when-let [sla (:sla class)]
                   (runtime-curve! sla time
                                   [:classes (:id class) :simulation :response-time-sla])))
               (record-node-arrival! [resource-id class-id]
                 (record! [:node-arrivals resource-id] 1)
                 (record! [:node-class-arrivals resource-id class-id] 1))
               (record-node-completion! [resource-id class-id residence]
                 (record! [:node-completions resource-id] 1)
                 (record! [:node-residence-sum resource-id] residence)
                 (record! [:node-class-completions resource-id class-id] 1)
                 (record! [:node-class-residence-sum resource-id class-id] residence))
               (start-service! [resource-id visit time]
                 (let [class-id (:class-id visit)
                       service (get-in classes [class-id :demands resource-id :service-time])
                       path [:classes class-id :demands resource-id :simulation :service-time]
                       duration-value (runtime-sample! service time path)]
                   (when-not (and (number? duration-value) (not (neg? duration-value))
                                  (Double/isFinite (double duration-value)))
                     (throw (ex-info "Service time must be finite and non-negative"
                                     {:code :invalid-runtime-value :path path :time time
                                      :class class-id :resource resource-id
                                      :value duration-value})))
                   (swap! stations
                          (fn [all]
                            (-> all
                                (update-in [resource-id :busy] inc)
                                (update-in [resource-id :busy-by-class class-id] (fnil inc 0)))))
                   (schedule! (+ time duration-value) 1 :service-complete
                              {:resource-id resource-id :visit visit})))
               (enqueue-visit! [resource-id visit time]
                 (let [class-id (:class-id visit)
                       visit (assoc visit :visit-start time)]
                   (record-node-arrival! resource-id class-id)
                   (swap! stations
                          (fn [all]
                            (-> all
                                (update-in [resource-id :queue] conj visit)
                                (update-in [resource-id :queued-by-class class-id] (fnil inc 0)))))))
               (dispatch-station! [resource-id time]
                 (loop []
                   (let [{:keys [kind capacity busy queue]} (get @stations resource-id)
                         available? (and (seq queue)
                                         (or (= :delay kind) (< busy capacity)))]
                     (when available?
                       (let [visit (peek queue)
                             class-id (:class-id visit)]
                         (swap! stations
                                (fn [all]
                                  (-> all
                                      (update-in [resource-id :queue] pop)
                                      (update-in [resource-id :queued-by-class class-id] dec))))
                         (start-service! resource-id visit time)
                        (recur))))))
               (dispatch-all! [time]
                 (doseq [resource-id (keys resources)] (dispatch-station! resource-id time)))
               (complete-cycle! [job time]
                 (let [class-id (:class-id job)
                       class (get classes class-id)
                       response (- time (:cycle-start job))
                       sla (class-sla class time)]
                   (record! [:class-completions class-id] 1)
                   (record! [:class-response-sum class-id] response)
                   (when sla (record! [:class-sla-sum class-id] sla))
                   (when (= :closed (:type class))
                     (let [{:keys [retire]} (get @closed-state class-id)]
                       (if (pos? retire)
                         (swap! closed-state update class-id
                                #(-> % (update :retire dec) (update :live dec)))
                         (let [think (runtime-sample!
                                      (:think-time class) time
                                      [:classes class-id :simulation :think-time])]
                           (schedule! (+ time think) 2 :think-complete
                                      {:job (dissoc job :route-index :remaining-visits)})))))))
               (enter-step! [job route-index time]
                 (let [class (get classes (:class-id job))
                       route (:route class)]
                   (if (= route-index (count route))
                     (complete-cycle! job time)
                     (let [resource-id (nth route route-index)
                           visit-curve (get-in class [:demands resource-id :visits])
                           path [:classes (:class-id job) :demands resource-id :simulation :visits]
                           expected (runtime-curve! visit-curve time path)]
                       (when (neg? expected)
                         (throw (ex-info "Expected visits became negative"
                                         {:code :invalid-runtime-value :path path :time time
                                          :class (:class-id job)
                                          :resource resource-id :value expected})))
                       (let [whole (long (Math/floor expected))
                             visits (+ whole (if (< (.nextDouble rng) (- expected whole)) 1 0))]
                         (if (zero? visits)
                           (enter-step! job (inc route-index) time)
                           (enqueue-visit! resource-id
                                           (assoc job :route-index route-index
                                                  :remaining-visits visits)
                                           time)))))))
               (begin-cycle! [job time]
                 (enter-step! (assoc job :cycle-start time) 0 time))
               (new-job! [class-id time]
                 (begin-cycle! {:id (swap! job-number inc) :class-id class-id} time))
               (schedule-next-open! [class-id now]
                 (let [class (get classes class-id)
                       interarrival (:interarrival class)
                       next-time
                       (if (= :exponential (:distribution interarrival))
                         (next-exponential-arrival
                          interarrival sampler-set now duration time-value
                          [:classes class-id :simulation :interarrival])
                         (let [interval (runtime-sample!
                                         interarrival now
                                         [:classes class-id :simulation :interarrival])]
                           (when-not (pos? interval)
                             (throw (ex-info "Interarrival sample did not advance time"
                                             {:code :nonadvancing-arrival
                                              :path [:classes class-id :simulation :interarrival]
                                              :time now :class class-id :sample interval})))
                           (+ now interval)))]
                   (when (and next-time (<= next-time now))
                     (throw (ex-info "Interarrival calculation did not advance time"
                                     {:code :nonadvancing-arrival
                                      :path [:classes class-id :simulation :interarrival]
                                      :time now :class class-id :next-time next-time})))
                   (when (and next-time (< next-time duration))
                     (schedule! next-time 2 :open-arrival {:class-id class-id}))))
               (apply-controls! [time]
                 (do
                   (doseq [[resource-id resource] resources]
                     (let [path [:resources resource-id :simulation :servers]
                           capacity (runtime-curve! (:servers resource) time path)]
                       (when-not (and (not (neg? capacity)) (== capacity (Math/floor capacity)))
                         (throw (ex-info "Server curve must produce non-negative integers"
                                         {:code :invalid-runtime-value :path path :time time
                                          :resource resource-id :value capacity})))
                       (swap! stations assoc-in [resource-id :capacity] (long capacity))))
                   (doseq [[class-id class] classes :when (= :closed (:type class))]
                     (let [path [:classes class-id :simulation :customers]
                           target-value (runtime-curve! (:customers class) time path)]
                       (when-not (and (not (neg? target-value))
                                      (== target-value (Math/floor target-value)))
                         (throw (ex-info "Customer curve must produce non-negative integers"
                                         {:code :invalid-runtime-value :path path :time time
                                          :class class-id :value target-value})))
                       (let [target (long target-value)
                             {:keys [live]} (get @closed-state class-id)]
                         (cond
                           (< target live)
                           (swap! closed-state assoc-in [class-id :retire] (- live target))

                           (> target live)
                           (do
                             (swap! closed-state assoc class-id {:live target :retire 0})
                             (dotimes [_ (- target live)] (new-job! class-id time)))

                           :else
                           (swap! closed-state assoc-in [class-id :retire] 0)))))))
               (handle-event! [event]
                 (let [time (:time event)]
                   (case (:type event)
                     :bucket (finish-bucket! time)
                     :control (apply-controls! time)
                     :open-arrival (do (new-job! (:class-id event) time)
                                       (schedule-next-open! (:class-id event) time))
                     :think-complete
                     (let [job (:job event)
                           class-id (:class-id job)
                           retire (get-in @closed-state [class-id :retire] 0)]
                       (if (pos? retire)
                         (swap! closed-state update class-id
                                #(-> % (update :retire dec) (update :live dec)))
                         (begin-cycle! job time)))
                     :service-complete
                     (let [resource-id (:resource-id event)
                           visit (:visit event)
                           class-id (:class-id visit)
                           residence (- time (:visit-start visit))]
                       (swap! stations
                              (fn [all]
                                (-> all
                                    (update-in [resource-id :busy] dec)
                                    (update-in [resource-id :busy-by-class class-id] dec))))
                       (record-node-completion! resource-id class-id residence)
                       (if (> (:remaining-visits visit) 1)
                         (enqueue-visit! resource-id (update visit :remaining-visits dec) time)
                         (enter-step! (dissoc visit :visit-start :remaining-visits)
                                      (inc (:route-index visit)) time))))))]
         ;; Initialize controls and closed populations, then seed open arrivals.
         (apply-controls! start-time)
         (doseq [[class-id class] classes :when (= :open (:type class))]
           (schedule-next-open! class-id start-time))
         ;; Metric boundaries precede all other events at the same timestamp.
         (schedule! 0.0 -1 :bucket {})
         (loop [boundary sample-period]
           (when (< boundary duration)
             (schedule! boundary -1 :bucket {})
             (recur (+ boundary sample-period))))
         (schedule! duration -1 :bucket {})
         ;; State-control events are derived from every discrete curve breakpoint.
         (let [control-times
               (->> (concat
                     (mapcat #(curve/change-times (:servers %)) (vals resources))
                     (mapcat #(if-let [c (:customers %)] (curve/change-times c) [])
                             (vals classes)))
                    (filter #(and (pos? %) (< % duration))) distinct sort)]
           (doseq [time control-times] (schedule! time 0 :control {})))
         (let [stop
               (loop []
                 (when (.isEmpty events)
                   (throw (ex-info "Simulation event queue emptied before duration" {})))
                 (when (cancelled?)
                   (throw (ex-info "Simulation cancelled" {:code :cancelled})))
                 (cond
                   (>= @event-count max-events)
                   {:complete? false :reason :event-budget :time (max 0.0 @current-time)}

                   (>= (System/nanoTime) deadline-nanos)
                   {:complete? false :reason :wall-time-budget :time (max 0.0 @current-time)}

                   :else
                   (let [first-event (.poll events)
                         time (:time first-event)]
                     (advance! time)
                     (if (and (= time duration) (= :bucket (:type first-event)))
                       (do (finish-bucket! time)
                           {:complete? true :reason :duration-complete :time duration})
                       (do
                         (handle-event! first-event)
                         (swap! event-count inc)
                         (while (and (not (.isEmpty events))
                                     (== time (double (:time (.peek events))))
                                     (< @event-count max-events)
                                     (< (System/nanoTime) deadline-nanos))
                           (let [event (.poll events)]
                             (handle-event! event)
                             (swap! event-count inc)))
                         (dispatch-all! time)
                         (recur))))))
               {:keys [total series]} @stats]
           {:model (:id m)
            :schema-version (:plimsoll/schema-version m)
            :method :discrete-event-simulation
            :empirical? true
            :complete? (:complete? stop)
            :stop-reason (:reason stop)
            :simulated-until (:time stop)
            :engine-version engine-version
            :rng {:algorithm random/algorithm :library "Apache Commons RNG"
                  :library-version random/library-version :seed seed}
            :duration duration
            :sample-period sample-period
            :warm-up warm-up
            :timeline timeline-value
            :events-processed @event-count
            :summary (metric-map total duration resources classes include-node-classes?)
            :series series
            :warnings (cond-> []
                        (not (:complete? stop))
                        (conj {:code :simulation-budget-exhausted
                               :message "Simulation stopped before its requested duration"
                               :reason (:reason stop)}))})))))))
