(ns plimsoll.layered-simulation
  "Compiled discrete-event simulation for schema-v3 layered models."
  (:require [plimsoll.curve :as curve]
            [plimsoll.distribution :as distribution]
            [plimsoll.model :as model]
            [plimsoll.random :as random]
            [plimsoll.timeline :as timeline])
  (:import [java.util ArrayDeque Comparator PriorityQueue]
           [org.apache.commons.rng UniformRandomProvider]
           [org.apache.commons.rng.sampling.distribution
            ZigguratSampler$Exponential ZigguratSampler$NormalizedGaussian]))

(def engine-version "2")

(def ^:private event-bucket 0)
(def ^:private event-service-complete 1)
(def ^:private event-think-complete 2)
(def ^:private event-open-arrival 3)

(def ^:private call-none 0)
(def ^:private call-synchronous 1)
(def ^:private call-asynchronous 2)
(def ^:private call-forwarding 3)

(def ^:private sampler-deterministic 0)
(def ^:private sampler-exponential-mean 1)
(def ^:private sampler-exponential-rate 2)
(def ^:private sampler-uniform 3)
(def ^:private sampler-normal 4)
(def ^:private sampler-lognormal 5)
(def ^:private sampler-dynamic 6)

(deftype SamplerSpec [^long kind ^double p1 ^double p2 dynamic])

(definterface IEvent
  (^double eventTime [])
  (^long eventPriority [])
  (^long eventSequence [])
  (^long eventKind [])
  (eventActivation [])
  (^long eventAuxiliary [])
  (resetEvent [^double time ^long priority ^long sequence ^long kind activation
               ^long auxiliary]))

(deftype Event
  [^:unsynchronized-mutable ^double time
   ^:unsynchronized-mutable ^long priority
   ^:unsynchronized-mutable ^long sequence
   ^:unsynchronized-mutable ^long kind
   ^:unsynchronized-mutable activation
   ^:unsynchronized-mutable ^long auxiliary]
  IEvent
  (eventTime [_] time)
  (eventPriority [_] priority)
  (eventSequence [_] sequence)
  (eventKind [_] kind)
  (eventActivation [_] activation)
  (eventAuxiliary [_] auxiliary)
  (resetEvent [_ new-time new-priority new-sequence new-kind new-activation new-auxiliary]
    (set! time new-time)
    (set! priority new-priority)
    (set! sequence new-sequence)
    (set! kind new-kind)
    (set! activation new-activation)
    (set! auxiliary new-auxiliary)))

(definterface IActivation
  (^long activationWorkload [])
  (setActivationId [^long value])
  (setActivationWorkload [^long value])
  (^long activationEntry [])
  (setActivationEntry [^long value])
  (^long activationActivity [])
  (setActivationActivity [^long value])
  (^long activationPhase [])
  (setActivationPhase [^long value])
  (^long activationRemainingCalls [])
  (setActivationRemainingCalls [^long value])
  (activationParent [])
  (setActivationParent [value])
  (^boolean activationRoot [])
  (setActivationRoot [^boolean value])
  (^double activationCycleStart [])
  (setActivationCycleStart [^double value])
  (^double activationTaskArrival [])
  (setActivationTaskArrival [^double value])
  (^double activationResourceArrival [])
  (setActivationResourceArrival [^double value])
  (setActivationResource [^long value]))

(deftype Activation
  [^:unsynchronized-mutable ^long id
   ^:unsynchronized-mutable ^long workload
   ^:unsynchronized-mutable ^long entry
   ^:unsynchronized-mutable ^long activity
   ^:unsynchronized-mutable ^long phase
   ^:unsynchronized-mutable ^long remainingCalls
   ^:unsynchronized-mutable parent
   ^:unsynchronized-mutable ^boolean root
   ^:unsynchronized-mutable ^double cycleStart
   ^:unsynchronized-mutable ^double taskArrival
   ^:unsynchronized-mutable ^double resourceArrival
   ^:unsynchronized-mutable ^long resource]
  IActivation
  (activationWorkload [_] workload)
  (setActivationId [_ value] (set! id value))
  (setActivationWorkload [_ value] (set! workload value))
  (activationEntry [_] entry)
  (setActivationEntry [_ value] (set! entry value))
  (activationActivity [_] activity)
  (setActivationActivity [_ value] (set! activity value))
  (activationPhase [_] phase)
  (setActivationPhase [_ value] (set! phase value))
  (activationRemainingCalls [_] remainingCalls)
  (setActivationRemainingCalls [_ value] (set! remainingCalls value))
  (activationParent [_] parent)
  (setActivationParent [_ value] (set! parent value))
  (activationRoot [_] root)
  (setActivationRoot [_ value] (set! root value))
  (activationCycleStart [_] cycleStart)
  (setActivationCycleStart [_ value] (set! cycleStart value))
  (activationTaskArrival [_] taskArrival)
  (setActivationTaskArrival [_ value] (set! taskArrival value))
  (activationResourceArrival [_] resourceArrival)
  (setActivationResourceArrival [_ value] (set! resourceArrival value))
  (setActivationResource [_ value] (set! resource value)))

(defn- event-comparator []
  (reify Comparator
    (compare [_ left right]
      (let [^Event left left
            ^Event right right
            by-time (Double/compare (.eventTime left) (.eventTime right))]
        (if (zero? by-time)
          (let [by-priority (Long/compare (.eventPriority left)
                                          (.eventPriority right))]
            (if (zero? by-priority)
              (Long/compare (.eventSequence left) (.eventSequence right))
              by-priority))
          by-time)))))

(defn- fixed-number? [value]
  (and (number? value) (Double/isFinite (double value))))

(defn- sampler-spec [spec context]
  (let [kind (:distribution spec)]
    (case kind
      :deterministic
      (if (fixed-number? (:value spec))
        (SamplerSpec. sampler-deterministic (double (:value spec)) 0.0 nil)
        (SamplerSpec. sampler-dynamic 0.0 0.0
                      (distribution/compile-distribution spec context)))

      :exponential
      (cond
        (fixed-number? (:mean spec))
        (SamplerSpec. sampler-exponential-mean (double (:mean spec)) 0.0 nil)

        (fixed-number? (:rate spec))
        (SamplerSpec. sampler-exponential-rate (double (:rate spec)) 0.0 nil)

        :else
        (SamplerSpec. sampler-dynamic 0.0 0.0
                      (distribution/compile-distribution spec context)))

      :uniform
      (if (and (fixed-number? (:min spec)) (fixed-number? (:max spec)))
        (SamplerSpec. sampler-uniform (double (:min spec)) (double (:max spec)) nil)
        (SamplerSpec. sampler-dynamic 0.0 0.0
                      (distribution/compile-distribution spec context)))

      :normal
      (if (and (fixed-number? (:mean spec)) (fixed-number? (:stddev spec)))
        (SamplerSpec. sampler-normal (double (:mean spec)) (double (:stddev spec)) nil)
        (SamplerSpec. sampler-dynamic 0.0 0.0
                      (distribution/compile-distribution spec context)))

      :lognormal
      (if (and (fixed-number? (:mean spec)) (fixed-number? (:stddev spec)))
        (SamplerSpec. sampler-lognormal (double (:mean spec)) (double (:stddev spec)) nil)
        (SamplerSpec. sampler-dynamic 0.0 0.0
                      (distribution/compile-distribution spec context)))

      (throw (ex-info "Unsupported layered simulation distribution"
                      {:distribution kind})))))

(defn- duration-spec [mean override]
  (sampler-spec
   (or override
       (if (zero? (double mean))
         {:distribution :deterministic :value 0.0}
         {:distribution :exponential :mean (double mean)}))
   :duration))

(defn- sample-spec
  [^SamplerSpec spec sampler-set ^UniformRandomProvider rng time]
  (case (.-kind spec)
    0 (.-p1 spec)
    1 (* (.-p1 spec)
         (.sample ^ZigguratSampler$Exponential (:exponential sampler-set)))
    2 (let [rate (.-p1 spec)]
        (if (zero? rate)
          Double/POSITIVE_INFINITY
          (/ (.sample ^ZigguratSampler$Exponential (:exponential sampler-set)) rate)))
    3 (+ (.-p1 spec) (* (.nextDouble rng) (- (.-p2 spec) (.-p1 spec))))
    4 (let [mean (.-p1 spec) stddev (.-p2 spec)]
        (if (zero? stddev)
          mean
          (loop []
            (let [value (+ mean (* stddev
                                   (.sample ^ZigguratSampler$NormalizedGaussian
                                            (:normal sampler-set))))]
              (if (neg? value) (recur) value)))))
    5 (let [mean (.-p1 spec) stddev (.-p2 spec)]
        (cond
          (zero? mean) 0.0
          (zero? stddev) mean
          :else
          (let [variance (* stddev stddev)
                sigma2 (Math/log (+ 1.0 (/ variance (* mean mean))))
                mu (- (Math/log mean) (/ sigma2 2.0))
                z (.sample ^ZigguratSampler$NormalizedGaussian (:normal sampler-set))]
            (Math/exp (+ mu (* (Math/sqrt sigma2) z))))))
    6 (distribution/sample (.-dynamic spec) sampler-set rng (max 0.0 time))))

(defn- call-kind [kind]
  (case kind
    :synchronous call-synchronous
    :asynchronous call-asynchronous
    :forwarding call-forwarding
    call-none))

(defn compile-model
  "Compile a normalized layered model to integer-indexed immutable metadata."
  [m]
  (let [resources (vec (:resources m))
        resource-index (into {} (map-indexed (fn [index resource]
                                              [(:id resource) index]) resources))
        entries (vec (for [[task-index task] (map-indexed vector (:tasks m))
                           entry (:entries task)]
                       {:source entry :task task-index :host (:host task)}))
        entry-index (into {} (map-indexed (fn [index entry]
                                           [(get-in entry [:source :id]) index]) entries))
        compiled-entries
        (mapv
         (fn [{:keys [source task host]}]
           {:id (:id source)
            :task task
            :activities
            (mapv
             (fn [activity]
               (let [call (:call activity)
                     service-time (double (:service-time activity 0.0))]
                 {:id (:id activity)
                  :service? (contains? activity :service-time)
                  :resource (when (contains? activity :service-time)
                              (get resource-index (or (:resource activity) host)))
                  :service
                  (duration-spec service-time
                                 (get-in activity [:simulation :service-time]))
                  :call-kind (call-kind (:type call))
                  :destination (when call (get entry-index (:destination call)))
                  :visits (double (:visits call 1.0))}))
             (:activities source))})
         entries)
        compiled-tasks
        (mapv (fn [task]
                {:id (:id task)
                 :capacity (if (= :infinite (:multiplicity task))
                             Long/MAX_VALUE
                             (long (:multiplicity task 1)))})
              (:tasks m))
        compiled-resources
        (mapv (fn [resource]
                {:id (:id resource)
                 :kind (:kind resource :queue)
                 :capacity (long (:servers resource 1))})
              resources)
        compiled-workloads
        (mapv
         (fn [workload]
           (let [simulation (:simulation workload)]
             {:id (:id workload)
              :type (:type workload)
              :entry (get entry-index (:entry workload))
              :customers (long (:customers workload 0))
              :arrival-rate (double (:arrival-rate workload 0.0))
              :interarrival
              (when (= :open (:type workload))
                (sampler-spec
                 (get simulation :interarrival
                      {:distribution :exponential :rate (:arrival-rate workload)})
                 :interarrival))
              :think
              (when (= :closed (:type workload))
                (duration-spec (:think-time workload 0.0)
                               (get simulation :think-time)))
              :sla (:response-time-sla workload)}))
         (:workloads m))]
    {:id (:id m)
     :schema-version (:plimsoll/schema-version m)
     :resources compiled-resources
     :tasks compiled-tasks
     :entries compiled-entries
     :workloads compiled-workloads}))

(defn- sample-count [expected ^UniformRandomProvider rng]
  (let [whole (long (Math/floor (double expected)))]
    (+ whole (if (< (.nextDouble rng) (- (double expected) whole)) 1 0))))

(defn- metric-array [n] (double-array n))
(defn- count-array [n] (long-array n))

(defn simulate
  "Run a schema-v3 layered model with retained task slots and nested calls."
  ([model-value] (simulate model-value {}))
  ([model-value overrides]
   (let [prepared (model/prepare-model model-value)]
     (when-not (:valid? prepared)
       (throw (ex-info "Layered simulation model is invalid" {:errors (:errors prepared)})))
     (let [m (:model prepared)]
       (when-not (= :layered (:model/type m))
         (throw (ex-info "Layered simulator requires :model/type :layered" {})))
       (let [duration (double (or (:duration overrides) (:duration m)
                                  (throw (ex-info "Simulation requires :duration"
                                                  {:code :missing-duration}))))
             sample-period (double (or (:sample-period overrides) (:sample-period m)
                                       (throw (ex-info "Simulation requires :sample-period"
                                                       {:code :missing-sample-period}))))
             warm-up (double (or (:warm-up overrides) (:warm-up m) 0.0))
             seed (random/normalize-seed (or (:seed overrides) (:seed m)
                                             (random/generate-seed)))
             timeline-value
             (timeline/timeline
              {:start-time (if (contains? overrides :start-time)
                             (:start-time overrides) (:start-time m))
               :display-time-zone (if (contains? overrides :display-time-zone)
                                    (:display-time-zone overrides)
                                    (:display-time-zone m))
               :time-unit (if (contains? overrides :time-unit)
                            (:time-unit overrides) (:time-unit m))})
             compiled (compile-model m)
             resources (:resources compiled)
             tasks (:tasks compiled)
             entries (:entries compiled)
             workloads (:workloads compiled)
             resource-count (count resources)
             task-count (count tasks)
             workload-count (count workloads)
             ^UniformRandomProvider rng (random/provider seed)
             samplers (distribution/samplers rng)
             ^PriorityQueue events (PriorityQueue. 256 (event-comparator))
             ^ArrayDeque event-pool (ArrayDeque.)
             ^ArrayDeque activation-pool (ArrayDeque.)
             ^objects resource-queues (object-array (mapv (fn [_] (ArrayDeque.)) resources))
             ^objects task-queues (object-array (mapv (fn [_] (ArrayDeque.)) tasks))
             ^longs resource-capacity (long-array (mapv :capacity resources))
             ^longs resource-busy (long-array resource-count)
             ^longs resource-queued (long-array resource-count)
             ^longs task-capacity (long-array (mapv :capacity tasks))
             ^longs task-busy (long-array task-count)
             ^longs task-queued (long-array task-count)
             ^longs workload-pop (long-array workload-count)

             ^doubles resource-last (metric-array resource-count)
             ^doubles resource-pop-area (metric-array resource-count)
             ^doubles resource-busy-area (metric-array resource-count)
             ^doubles resource-bucket-pop-area (metric-array resource-count)
             ^doubles resource-bucket-busy-area (metric-array resource-count)
             ^longs resource-arrivals (count-array resource-count)
             ^longs resource-completions (count-array resource-count)
             ^doubles resource-residence (metric-array resource-count)
             ^longs resource-bucket-arrivals (count-array resource-count)
             ^longs resource-bucket-completions (count-array resource-count)
             ^doubles resource-bucket-residence (metric-array resource-count)

             ^doubles task-last (metric-array task-count)
             ^doubles task-pop-area (metric-array task-count)
             ^doubles task-busy-area (metric-array task-count)
             ^doubles task-bucket-pop-area (metric-array task-count)
             ^doubles task-bucket-busy-area (metric-array task-count)
             ^longs task-arrivals (count-array task-count)
             ^longs task-completions (count-array task-count)
             ^doubles task-residence (metric-array task-count)
             ^longs task-bucket-arrivals (count-array task-count)
             ^longs task-bucket-completions (count-array task-count)
             ^doubles task-bucket-residence (metric-array task-count)

             ^doubles workload-last (metric-array workload-count)
             ^doubles workload-pop-area (metric-array workload-count)
             ^doubles workload-bucket-pop-area (metric-array workload-count)
             ^longs workload-completions (count-array workload-count)
             ^doubles workload-response (metric-array workload-count)
             ^longs workload-bucket-completions (count-array workload-count)
             ^doubles workload-bucket-response (metric-array workload-count)

             ^longs work (long-array 8)
             ;; 0 pops, 1 pushes, 2 queue ops, 3 task dispatches,
             ;; 4 resource dispatches, 5 metric updates, 6 activations created,
             ;; 7 activations reused.
             ^longs sequence-number (long-array 1)
             ^longs activation-number (long-array 1)
             ^java.util.ArrayList series (java.util.ArrayList.)
             cancelled? (or (:cancelled? overrides) (constantly false))
             progress (or (:progress overrides) (constantly nil))
             max-events (long (or (:max-events overrides) Long/MAX_VALUE))
             wall-start (System/nanoTime)
             max-wall-time-ms (:max-wall-time-ms overrides)
             deadline-nanos (if max-wall-time-ms
                              (+ wall-start (long (* 1.0e6 (double max-wall-time-ms))))
                              Long/MAX_VALUE)
             start-time (- warm-up)]
         (letfn [(recording-time [time] (max 0.0 (double time)))
                 (touch-resource! [resource time]
                   (let [to (recording-time time)
                         from (aget resource-last resource)
                         dt (- to from)]
                     (when (pos? dt)
                       (let [population (+ (aget resource-busy resource)
                                           (aget resource-queued resource))
                             busy (aget resource-busy resource)
                             pop-value (* dt population)
                             busy-value (* dt busy)]
                         (aset-double resource-pop-area resource
                                      (+ (aget resource-pop-area resource) pop-value))
                         (aset-double resource-busy-area resource
                                      (+ (aget resource-busy-area resource) busy-value))
                         (aset-double resource-bucket-pop-area resource
                                      (+ (aget resource-bucket-pop-area resource) pop-value))
                         (aset-double resource-bucket-busy-area resource
                                      (+ (aget resource-bucket-busy-area resource) busy-value))
                         (aset-double resource-last resource to)
                         (aset-long work 5 (inc (aget work 5)))))))
                 (touch-task! [task time]
                   (let [to (recording-time time)
                         from (aget task-last task)
                         dt (- to from)]
                     (when (pos? dt)
                       (let [population (+ (aget task-busy task) (aget task-queued task))
                             busy (aget task-busy task)
                             pop-value (* dt population)
                             busy-value (* dt busy)]
                         (aset-double task-pop-area task
                                      (+ (aget task-pop-area task) pop-value))
                         (aset-double task-busy-area task
                                      (+ (aget task-busy-area task) busy-value))
                         (aset-double task-bucket-pop-area task
                                      (+ (aget task-bucket-pop-area task) pop-value))
                         (aset-double task-bucket-busy-area task
                                      (+ (aget task-bucket-busy-area task) busy-value))
                         (aset-double task-last task to)
                         (aset-long work 5 (inc (aget work 5)))))))
                 (touch-workload! [workload time]
                   (let [to (recording-time time)
                         from (aget workload-last workload)
                         dt (- to from)]
                     (when (pos? dt)
                       (let [value (* dt (aget workload-pop workload))]
                         (aset-double workload-pop-area workload
                                      (+ (aget workload-pop-area workload) value))
                         (aset-double workload-bucket-pop-area workload
                                      (+ (aget workload-bucket-pop-area workload) value))
                         (aset-double workload-last workload to)
                         (aset-long work 5 (inc (aget work 5)))))))
                 (new-event! [time priority kind activation auxiliary]
                   (let [^Event event (or (.pollFirst event-pool)
                                          (Event. 0.0 0 0 0 nil 0))]
                     (.resetEvent event
                                  (double time)
                                  (long priority)
                                  (long (aset-long sequence-number 0
                                                   (inc (aget sequence-number 0))))
                                  (long kind) activation (long auxiliary))
                     (.add events event)
                     (aset-long work 1 (inc (aget work 1)))))
                 (schedule! [time priority kind activation auxiliary]
                   (when (and (Double/isFinite (double time))
                              (<= (double time) duration))
                     (new-event! time priority kind activation auxiliary)))
                 (new-activation! [workload entry parent root cycle-start]
                   (let [id (aset-long activation-number 0
                                       (inc (aget activation-number 0)))
                         ^Activation activation (.pollFirst activation-pool)]
                     (if activation
                       (do
                         (.setActivationId activation (long id))
                         (.setActivationWorkload activation (long workload))
                         (.setActivationEntry activation (long entry))
                         (.setActivationActivity activation 0)
                         (.setActivationPhase activation 0)
                         (.setActivationRemainingCalls activation 0)
                         (.setActivationParent activation parent)
                         (.setActivationRoot activation (boolean root))
                         (.setActivationCycleStart activation (double cycle-start))
                         (.setActivationTaskArrival activation 0.0)
                         (.setActivationResourceArrival activation 0.0)
                         (.setActivationResource activation -1)
                         (aset-long work 7 (inc (aget work 7)))
                         activation)
                       (do
                         (aset-long work 6 (inc (aget work 6)))
                         (Activation. id workload entry 0 0 0 parent
                                      (boolean root) (double cycle-start)
                                      0.0 0.0 -1)))))
                 (recycle-activation! [^Activation activation]
                   (.setActivationParent activation nil)
                   (.addFirst activation-pool activation))
                 (record-resource-arrival! [resource]
                   (aset-long resource-arrivals resource
                              (inc (aget resource-arrivals resource)))
                   (aset-long resource-bucket-arrivals resource
                              (inc (aget resource-bucket-arrivals resource))))
                 (record-resource-completion! [resource residence]
                   (aset-long resource-completions resource
                              (inc (aget resource-completions resource)))
                   (aset-long resource-bucket-completions resource
                              (inc (aget resource-bucket-completions resource)))
                   (aset-double resource-residence resource
                                (+ (aget resource-residence resource) residence))
                   (aset-double resource-bucket-residence resource
                                (+ (aget resource-bucket-residence resource) residence)))
                 (record-task-arrival! [task]
                   (aset-long task-arrivals task (inc (aget task-arrivals task)))
                   (aset-long task-bucket-arrivals task
                              (inc (aget task-bucket-arrivals task))))
                 (record-task-completion! [task residence]
                   (aset-long task-completions task (inc (aget task-completions task)))
                   (aset-long task-bucket-completions task
                              (inc (aget task-bucket-completions task)))
                   (aset-double task-residence task
                                (+ (aget task-residence task) residence))
                   (aset-double task-bucket-residence task
                                (+ (aget task-bucket-residence task) residence)))
                 (start-resource-service! [resource ^Activation activation time]
                   (let [entry (nth entries (.activationEntry activation))
                         activity (nth (:activities entry) (.activationActivity activation))
                         duration-value (sample-spec (:service activity) samplers rng time)]
                     (when-not (and (Double/isFinite duration-value)
                                    (not (neg? duration-value)))
                       (throw (ex-info "Layered service time must be finite and non-negative"
                                       {:code :invalid-runtime-value :time time})))
                     (touch-resource! resource time)
                     (aset-long resource-busy resource
                                (inc (aget resource-busy resource)))
                     (.setActivationResource activation (long resource))
                     (schedule! (+ time duration-value) 1 event-service-complete
                                activation resource)))
                 (dispatch-resource! [resource time]
                   (let [^ArrayDeque queue (aget resource-queues resource)
                         delay? (= :delay (:kind (nth resources resource)))]
                     (loop []
                       (when (and (not (.isEmpty queue))
                                  (or delay?
                                      (< (aget resource-busy resource)
                                         (aget resource-capacity resource))))
                         (touch-resource! resource time)
                         (let [^Activation activation (.pollFirst queue)]
                           (aset-long resource-queued resource
                                      (dec (aget resource-queued resource)))
                           (aset-long work 2 (inc (aget work 2)))
                           (aset-long work 4 (inc (aget work 4)))
                           (start-resource-service! resource activation time)
                           (recur))))))
                 (enqueue-resource! [resource ^Activation activation time]
                   (let [^ArrayDeque queue (aget resource-queues resource)]
                     (touch-resource! resource time)
                     (.setActivationResourceArrival activation (double time))
                     (.addLast queue activation)
                     (aset-long resource-queued resource
                                (inc (aget resource-queued resource)))
                     (aset-long work 2 (inc (aget work 2)))
                     (record-resource-arrival! resource)
                     (dispatch-resource! resource time)))
                 (complete-workload! [^Activation activation time]
                   (let [workload (.activationWorkload activation)
                         response (- time (.activationCycleStart activation))
                         spec (nth workloads workload)]
                     (when (>= time 0.0)
                       (aset-long workload-completions workload
                                  (inc (aget workload-completions workload)))
                       (aset-long workload-bucket-completions workload
                                  (inc (aget workload-bucket-completions workload)))
                       (aset-double workload-response workload
                                    (+ (aget workload-response workload) response))
                       (aset-double workload-bucket-response workload
                                    (+ (aget workload-bucket-response workload) response)))
                     (touch-workload! workload time)
                     (aset-long workload-pop workload (dec (aget workload-pop workload)))
                     (when (= :closed (:type spec))
                       (let [think (sample-spec (:think spec) samplers rng time)]
                         (schedule! (+ time think) 2 event-think-complete nil workload)))))
                 (release-task! [^Activation activation time]
                   (let [entry (nth entries (.activationEntry activation))
                         task (:task entry)
                         ^ArrayDeque queue (aget task-queues task)]
                     (touch-task! task time)
                     (aset-long task-busy task (dec (aget task-busy task)))
                     (record-task-completion! task (- time (.activationTaskArrival activation)))
                     (loop []
                       (when (and (not (.isEmpty queue))
                                  (< (aget task-busy task) (aget task-capacity task)))
                         (touch-task! task time)
                         (let [^Activation waiting (.pollFirst queue)]
                           (aset-long task-queued task (dec (aget task-queued task)))
                           (aset-long task-busy task (inc (aget task-busy task)))
                           (aset-long work 2 (inc (aget work 2)))
                           (aset-long work 3 (inc (aget work 3)))
                           (drive! waiting time)
                           (recur))))))
                 (finish-entry! [^Activation activation time]
                   (let [parent (.activationParent activation)
                         root? (.activationRoot activation)]
                     (release-task! activation time)
                     (cond
                       parent
                       (let [^Activation caller parent]
                         (recycle-activation! activation)
                         (if (pos? (.activationRemainingCalls caller))
                           (drive! caller time)
                           (do
                             (.setActivationActivity caller
                                                     (inc (.activationActivity caller)))
                             (.setActivationPhase caller 0)
                             (drive! caller time))))

                       root?
                       (do (complete-workload! activation time)
                           (recycle-activation! activation))

                       :else
                       (recycle-activation! activation))))
                 (start-entry! [^Activation activation time]
                   (let [entry (nth entries (.activationEntry activation))
                         task (:task entry)
                         ^ArrayDeque queue (aget task-queues task)]
                     (.setActivationTaskArrival activation (double time))
                     (record-task-arrival! task)
                     (touch-task! task time)
                     (if (< (aget task-busy task) (aget task-capacity task))
                       (do
                         (aset-long task-busy task (inc (aget task-busy task)))
                         (aset-long work 3 (inc (aget work 3)))
                         (drive! activation time))
                       (do
                         (.addLast queue activation)
                         (aset-long task-queued task (inc (aget task-queued task)))
                         (aset-long work 2 (inc (aget work 2)))))))
                 (begin-workload! [workload time]
                   (let [spec (nth workloads workload)
                         activation (new-activation! workload (:entry spec) nil true time)]
                     (touch-workload! workload time)
                     (aset-long workload-pop workload (inc (aget workload-pop workload)))
                     (start-entry! activation time)))
                 (spawn-call! [^Activation caller destination parent root cycle-start time]
                   (let [child (new-activation! (.activationWorkload caller)
                                                destination parent root
                                                cycle-start)]
                     (start-entry! child time)))
                 (drive! [^Activation activation time]
                   (loop []
                     (let [entry (nth entries (.activationEntry activation))
                           activities (:activities entry)
                           activity-index (.activationActivity activation)]
                       (if (>= activity-index (count activities))
                         (finish-entry! activation time)
                         (let [activity (nth activities activity-index)
                               phase (.activationPhase activation)]
                           (cond
                             (and (zero? phase) (:service? activity))
                             (do
                               (.setActivationPhase activation 1)
                               (enqueue-resource! (:resource activity) activation time))

                             (and (zero? phase) (not (:service? activity)))
                             (do (.setActivationPhase activation 1) (recur))

                             (= 1 phase)
                             (let [kind (:call-kind activity)]
                               (if (= call-none kind)
                                 (do
                                   (.setActivationActivity activation (inc activity-index))
                                   (.setActivationPhase activation 0)
                                   (recur))
                                 (let [remaining (if (pos? (.activationRemainingCalls activation))
                                                   (.activationRemainingCalls activation)
                                                   (sample-count (:visits activity) rng))]
                                   (.setActivationRemainingCalls activation remaining)
                                   (case kind
                                     1
                                     (if (zero? remaining)
                                       (do
                                         (.setActivationActivity activation
                                                                 (inc activity-index))
                                         (.setActivationPhase activation 0)
                                         (recur))
                                       (do
                                         (.setActivationRemainingCalls activation
                                                                       (dec remaining))
                                         (spawn-call! activation (:destination activity)
                                                      activation false
                                                      (.activationCycleStart activation)
                                                      time)))

                                     2
                                     (do
                                       (dotimes [_ remaining]
                                         (spawn-call! activation (:destination activity)
                                                      nil false
                                                      (.activationCycleStart activation) time))
                                       (.setActivationRemainingCalls activation 0)
                                       (.setActivationActivity activation (inc activity-index))
                                       (.setActivationPhase activation 0)
                                       (recur))

                                     3
                                     (do
                                       (when-not (= 1 remaining)
                                         (throw (ex-info
                                                 "Forwarding calls require exactly one sampled visit"
                                                 {:code :invalid-forwarding-visits})))
                                       (let [parent (.activationParent activation)
                                             root? (.activationRoot activation)
                                             cycle-start (.activationCycleStart activation)
                                             destination (:destination activity)]
                                         (release-task! activation time)
                                         (spawn-call! activation destination parent root?
                                                      cycle-start time)
                                         (recycle-activation! activation)))))))

                             :else
                             (throw (ex-info "Invalid activation phase"
                                             {:phase phase}))))))))
                 (complete-service! [^Activation activation resource time]
                   (touch-resource! resource time)
                   (aset-long resource-busy resource
                              (dec (aget resource-busy resource)))
                   (record-resource-completion!
                    resource (- time (.activationResourceArrival activation)))
                   (dispatch-resource! resource time)
                   (drive! activation time))
                 (schedule-next-open! [workload time]
                   (let [spec (nth workloads workload)
                         interval (sample-spec (:interarrival spec) samplers rng time)]
                     (when (and (Double/isFinite interval) (pos? interval))
                       (schedule! (+ time interval) 2 event-open-arrival nil workload))))
                 (flush-bucket! [time bucket-start]
                   (dotimes [resource resource-count] (touch-resource! resource time))
                   (dotimes [task task-count] (touch-task! task time))
                   (dotimes [workload workload-count] (touch-workload! workload time))
                   (let [width (- time bucket-start)
                         classes
                         (into {}
                               (map-indexed
                                (fn [index workload]
                                  (let [completed (aget workload-bucket-completions index)]
                                    [(:id workload)
                                     {:throughput (/ completed width)
                                      :response-time (when (pos? completed)
                                                       (/ (aget workload-bucket-response index)
                                                          completed))
                                      :queue-length (/ (aget workload-bucket-pop-area index)
                                                       width)
                                      :response-time-sla (:sla workload)
                                      :sla-met nil}]))
                                workloads))
                         nodes
                         (into {}
                               (map-indexed
                                (fn [index resource]
                                  (let [completed (aget resource-bucket-completions index)]
                                    [(:id resource)
                                     {:arrival-rate (/ (aget resource-bucket-arrivals index) width)
                                      :residence-time (when (pos? completed)
                                                        (/ (aget resource-bucket-residence index)
                                                           completed))
                                      :queue-length (/ (aget resource-bucket-pop-area index) width)
                                      :utilization (/ (aget resource-bucket-busy-area index) width)
                                      :utilization-per-server
                                      (/ (aget resource-bucket-busy-area index)
                                         (* width (max 1 (:capacity resource))))}]))
                                resources))
                         task-values
                         (into {}
                               (map-indexed
                                (fn [index task]
                                  (let [completed (aget task-bucket-completions index)
                                        capacity (:capacity task)]
                                    [(:id task)
                                     {:arrival-rate (/ (aget task-bucket-arrivals index) width)
                                      :residence-time (when (pos? completed)
                                                        (/ (aget task-bucket-residence index)
                                                           completed))
                                      :queue-length (/ (aget task-bucket-pop-area index) width)
                                      :utilization (/ (aget task-bucket-busy-area index) width)
                                      :utilization-per-server
                                      (when-not (= Long/MAX_VALUE capacity)
                                        (/ (aget task-bucket-busy-area index)
                                           (* width capacity)))}]))
                                tasks))]
                     (.add series {:start bucket-start :end time
                                   :classes classes :nodes nodes :tasks task-values})
                     (java.util.Arrays/fill resource-bucket-pop-area 0.0)
                     (java.util.Arrays/fill resource-bucket-busy-area 0.0)
                     (java.util.Arrays/fill resource-bucket-arrivals 0)
                     (java.util.Arrays/fill resource-bucket-completions 0)
                     (java.util.Arrays/fill resource-bucket-residence 0.0)
                     (java.util.Arrays/fill task-bucket-pop-area 0.0)
                     (java.util.Arrays/fill task-bucket-busy-area 0.0)
                     (java.util.Arrays/fill task-bucket-arrivals 0)
                     (java.util.Arrays/fill task-bucket-completions 0)
                     (java.util.Arrays/fill task-bucket-residence 0.0)
                     (java.util.Arrays/fill workload-bucket-pop-area 0.0)
                     (java.util.Arrays/fill workload-bucket-completions 0)
                     (java.util.Arrays/fill workload-bucket-response 0.0)))
                 (summary [horizon]
                   (let [width (max 1.0e-12 (double horizon))]
                   (dotimes [resource resource-count] (touch-resource! resource horizon))
                   (dotimes [task task-count] (touch-task! task horizon))
                   (dotimes [workload workload-count] (touch-workload! workload horizon))
                   {:classes
                    (into {}
                          (map-indexed
                           (fn [index workload]
                             (let [completed (aget workload-completions index)
                                   response (when (pos? completed)
                                              (/ (aget workload-response index) completed))
                                   sla (:sla workload)]
                               [(:id workload)
                                {:throughput (/ completed width)
                                 :response-time response
                                 :queue-length (/ (aget workload-pop-area index) width)
                                 :response-time-sla sla
                                 :sla-met (when (and response sla) (<= response sla))}]))
                           workloads))
                    :nodes
                    (into {}
                          (map-indexed
                           (fn [index resource]
                             (let [completed (aget resource-completions index)]
                               [(:id resource)
                                {:arrival-rate (/ (aget resource-arrivals index) width)
                                 :residence-time (when (pos? completed)
                                                   (/ (aget resource-residence index) completed))
                                 :queue-length (/ (aget resource-pop-area index) width)
                                 :utilization (/ (aget resource-busy-area index) width)
                                 :utilization-per-server
                                 (/ (aget resource-busy-area index)
                                    (* width (max 1 (:capacity resource))))}]))
                           resources))
                    :tasks
                    (into {}
                          (map-indexed
                           (fn [index task]
                             (let [completed (aget task-completions index)
                                   capacity (:capacity task)]
                               [(:id task)
                                {:arrival-rate (/ (aget task-arrivals index) width)
                                 :residence-time (when (pos? completed)
                                                   (/ (aget task-residence index) completed))
                                 :queue-length (/ (aget task-pop-area index) width)
                                 :utilization (/ (aget task-busy-area index) width)
                                 :utilization-per-server
                                 (when-not (= Long/MAX_VALUE capacity)
                                   (/ (aget task-busy-area index)
                                      (* width capacity)))}]))
                           tasks))}))
                 (result-value [complete? stop-reason horizon]
                   {:model (:id compiled)
                    :schema-version 3
                    :method :layered-discrete-event-simulation
                    :empirical? true
                    :complete? complete?
                    :stop-reason stop-reason
                    :simulated-until horizon
                    :engine-version engine-version
                    :rng {:algorithm random/algorithm :library "Apache Commons RNG"
                          :library-version random/library-version :seed seed}
                    :duration duration
                    :sample-period sample-period
                    :warm-up warm-up
                    :timeline timeline-value
                    :events-processed (aget work 0)
                    :engine-work
                    {:events-popped (aget work 0)
                     :events-pushed (aget work 1)
                     :queue-operations (aget work 2)
                     :task-dispatches (aget work 3)
                     :resource-dispatches (aget work 4)
                     :metric-state-updates (aget work 5)
                     :activations-created (aget work 6)
                     :activations-reused (aget work 7)}
                    :summary (summary horizon)
                    :series (vec series)
                    :warnings (cond-> []
                                (not complete?)
                                (conj {:code :simulation-budget-exhausted
                                       :message "Simulation stopped before its requested duration"
                                       :reason stop-reason}))})]
           ;; Seed closed populations and open arrival streams.
           (doseq [[workload-index workload] (map-indexed vector workloads)]
             (if (= :closed (:type workload))
               (dotimes [_ (:customers workload)]
                 (begin-workload! workload-index start-time))
               (schedule-next-open! workload-index start-time)))
           (schedule! 0.0 -1 event-bucket nil 0)
           (loop [boundary sample-period]
             (when (< boundary duration)
               (schedule! boundary -1 event-bucket nil 0)
               (recur (+ boundary sample-period))))
           (schedule! duration -1 event-bucket nil 0)
           (loop [bucket-start 0.0 last-time start-time]
             (when (.isEmpty events)
               (throw (ex-info "Layered simulation event queue emptied before duration" {})))
             (when (cancelled?)
               (throw (ex-info "Simulation cancelled" {:code :cancelled})))
             (cond
               (>= (aget work 0) max-events)
               (result-value false :event-budget last-time)

               (>= (System/nanoTime) deadline-nanos)
               (result-value false :wall-time-budget last-time)

               :else
             (let [^Event event (.poll events)
                   time (.eventTime event)
                   kind (.eventKind event)
                   activation (.eventActivation event)
                   auxiliary (.eventAuxiliary event)]
               (aset-long work 0 (inc (aget work 0)))
               (let [next-bucket-start
                     (case kind
                       0 (do
                           (when (pos? time)
                             (flush-bucket! time bucket-start)
                             (progress {:time time :duration duration
                                        :fraction (/ time duration)}))
                           time)
                       1 (do (complete-service! activation auxiliary time) bucket-start)
                       2 (do (begin-workload! auxiliary time) bucket-start)
                       3 (do (begin-workload! auxiliary time)
                             (schedule-next-open! auxiliary time)
                             bucket-start))]
                 (.resetEvent event 0.0 0 0 0 nil 0)
                 (.addFirst event-pool event)
                 (if (and (= time duration) (= kind event-bucket))
                   (result-value true :duration-complete duration)
                   (recur next-bucket-start time))))))))))))
