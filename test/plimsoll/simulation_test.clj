(ns plimsoll.simulation-test
  (:require [plimsoll.curve :as curve]
            [plimsoll.distribution :as distribution]
            [plimsoll.model :as model]
            [plimsoll.random :as random]
            [plimsoll.simulation :as simulation]
            [plimsoll.simulation-experiment :as experiment]
            [plimsoll.simulation-export :as export]
            [plimsoll.simulation-runner :as runner]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import [java.io File]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files]
           [javax.imageio ImageIO]))

(def seed "00000000000000000000000000000001")

(def deterministic-model
  {:plimsoll/schema-version 2
   :id :deterministic
   :duration 4.0
   :sample-period 1.0
   :seed seed
   :resources [{:id :cpu}]
   :classes
   [{:id :requests
     :type :open
     :arrival-rate 2.0
     :route [:cpu]
     :simulation {:interarrival {:distribution :deterministic :value 0.5}}
     :demands
     {:cpu {:visits 1.0
            :service-time 0.1
            :simulation {:service-time {:distribution :deterministic :value 0.1}}}}}]})

(def layered-deterministic-model
  {:plimsoll/schema-version 3
   :model/type :layered
   :id :layered-deterministic
   :duration 1.0
   :sample-period 0.5
   :seed seed
   :resources [{:id :web-cpu} {:id :database}]
   :tasks
   [{:id :web :multiplicity 2 :host :web-cpu
     :entries [{:id :web/handle
                :activities
                [{:id :accept :service-time 0.01
                  :simulation {:service-time {:distribution :deterministic :value 0.01}}}
                 {:id :query :call {:type :synchronous
                                    :destination :database/query}}
                 {:id :respond :service-time 0.01
                  :simulation {:service-time {:distribution :deterministic :value 0.01}}}]}]}
    {:id :database-task :multiplicity 1 :host :database
     :entries [{:id :database/query
                :activities
                [{:id :execute :service-time 0.02
                  :simulation {:service-time {:distribution :deterministic :value 0.02}}}]}]}]
   :workloads [{:id :clients :type :closed :customers 2 :think-time 0.0
                :simulation {:think-time {:distribution :deterministic :value 0.0}}
                :entry :web/handle}]})

(deftest layered-simulation-holds-task-slots-without-holding-processors
  (let [result (simulation/simulate layered-deterministic-model)
        summary (:summary result)]
    (is (= :layered-discrete-event-simulation (:method result)))
    (is (= 3 (:schema-version result)))
    (is (= 2.0 (get-in summary [:tasks :web :utilization])))
    (is (= 1.0 (get-in summary [:tasks :web :utilization-per-server])))
    (is (< (get-in summary [:nodes :web-cpu :utilization]) 1.0))
    (is (= (get-in summary [:classes :clients :response-time])
           (get-in summary [:tasks :web :residence-time])))
    (is (pos? (get-in result [:engine-work :activations-reused])))))

(deftest layered-seed-replays-continuations-and-metrics
  (is (= (simulation/simulate layered-deterministic-model)
         (simulation/simulate layered-deterministic-model))))

(deftest layered-simulation-honors-event-budgets-with-partial-results
  (let [result (simulation/simulate layered-deterministic-model {:max-events 20})]
    (is (false? (:complete? result)))
    (is (= :event-budget (:stop-reason result)))
    (is (= 20 (:events-processed result)))
    (is (< (:simulated-until result) (:duration result)))
    (is (= :simulation-budget-exhausted (-> result :warnings first :code)))))

(deftest layered-simulation-honors-expired-wall-time-budgets
  (let [result (simulation/simulate layered-deterministic-model {:max-wall-time-ms 0})]
    (is (false? (:complete? result)))
    (is (= :wall-time-budget (:stop-reason result)))
    (is (zero? (:events-processed result)))))

(deftest replication-seeds-are-stable-distinct-and-native
  (let [seeds (mapv #(random/derive-seed seed %) (range 4))]
    (is (= seeds (mapv #(random/derive-seed seed %) (range 4))))
    (is (= 4 (count (distinct seeds))))
    (is (every? #(re-matches #"[0-9a-f]{32}" %) seeds))))

(deftest layered-replications-replay-independent-of-worker-scheduling
  (let [options {:seed seed :replications 4 :threads 2}
        first-run (experiment/run layered-deterministic-model options)
        replay (experiment/run layered-deterministic-model options)]
    (is (= first-run replay))
    (is (= :independent-replications (:method first-run)))
    (is (= 4 (get-in first-run [:replications :completed])))
    (is (= 4 (count (get-in first-run [:rng :replication-seeds]))))))

(deftest precision-stopping-is-evaluated-between-parallel-waves
  (let [result (experiment/run layered-deterministic-model
                               {:seed seed :replications 8 :min-replications 3
                                :threads 2 :relative-error 0.01})]
    (is (:complete? result))
    (is (= :precision-reached (:stop-reason result)))
    (is (= 4 (get-in result [:replications :completed])))
    (is (true? (get-in result [:precision :met?])))
    (is (zero? (get-in result [:precision :metrics :classes :clients
                               :throughput :relative-half-width])))))

(deftest replication-event-budget-stops-the-experiment-structurally
  (let [result (experiment/run layered-deterministic-model
                               {:seed seed :replications 4 :threads 2 :max-events 20})]
    (is (false? (:complete? result)))
    (is (= :event-budget (:stop-reason result)))
    (is (= 2 (get-in result [:replications :attempted])))
    (is (zero? (get-in result [:replications :completed])))))

(deftest curve-dsl-supports-keyframes-primitives-and-composition
  (let [linear (curve/compile {:curve :keyframes :points [[0 1] [10 3]]})
        step (curve/compile {:curve :keyframes :interpolation :step
                             :points [[0 1] [5 4]]})
        pulse (curve/compile {:curve :pulse :start 2 :end 4 :low 1 :high 5})
        composed (curve/compile {:curve :compose :op :multiply :args [linear pulse]})]
    (is (= 2.0 (curve/eval-at linear 5)))
    (is (= 1.0 (curve/eval-at step 4.999)))
    (is (= 4.0 (curve/eval-at step 5)))
    (is (= 7.5 (curve/eval-at composed 2.5)))
    (is (= [0.0 2.0 4.0 10.0] (curve/change-times composed)))
    (is (curve/stepwise? step))
    (is (not (curve/stepwise? linear)))))

(deftest commons-rng-native-seed-has-a-golden-primary-stream
  (let [rng (random/provider seed)]
    (is (= [131072 35459252224001 576535519371067973
            -8536533096778751167 4866527886176355657]
           (vec (repeatedly 5 #(.nextLong rng)))))))

(deftest deterministic-queue-has-hand-calculated-metrics
  (let [result (simulation/simulate deterministic-model)
        summary (:summary result)]
    (is (= :discrete-event-simulation (:method result)))
    (is (= seed (get-in result [:rng :seed])))
    (is (= 4 (count (:series result))))
    (is (= 1.75 (get-in summary [:classes :requests :throughput])))
    (is (< (Math/abs (- 0.1 (get-in summary [:classes :requests :response-time]))) 1.0e-12))
    (is (< (Math/abs (- 0.175 (get-in summary [:classes :requests :queue-length]))) 1.0e-12))
    (is (< (Math/abs (- 0.175 (get-in summary [:nodes :cpu :utilization]))) 1.0e-12))))

(deftest identical-seed-replays-complete-result
  (is (= (simulation/simulate deterministic-model)
         (simulation/simulate deterministic-model))))

(deftest complete-engine-output-has-a-golden-fixture
  (let [class-metrics {:throughput 1.0
                       :response-time 0.09999999999999998
                       :queue-length 0.09999999999999998
                       :response-time-sla nil
                       :sla-met nil}
        node-metrics {:arrival-rate 1.0
                      :residence-time 0.09999999999999998
                      :queue-length 0.09999999999999998
                      :utilization 0.09999999999999998
                      :utilization-per-server 0.09999999999999998}
        scopes {:classes {:requests class-metrics} :nodes {:cpu node-metrics}}
        expected {:model :deterministic
                  :schema-version 2
                  :method :discrete-event-simulation
                  :empirical? true
                  :complete? true
                  :stop-reason :duration-complete
                  :simulated-until 1.0
                  :engine-version "1"
                  :rng {:algorithm "XO_RO_SHI_RO_128_PP"
                        :library "Apache Commons RNG"
                        :library-version "1.7"
                        :seed seed}
                  :duration 1.0
                  :sample-period 1.0
                  :warm-up 0.0
                  :timeline {:start-time nil :display-time-zone nil
                             :time-unit :seconds :seconds-per-unit 1.0}
                  :events-processed 3
                  :summary scopes
                  :series [(assoc scopes :start 0.0 :end 1.0)]
                  :warnings []}]
    (is (= expected
           (simulation/simulate
            (assoc deterministic-model :duration 1.0 :sample-period 1.0))))))

(deftest ordinary-simulation-honors-event-budgets
  (let [result (simulation/simulate deterministic-model {:max-events 2})]
    (is (false? (:complete? result)))
    (is (= :event-budget (:stop-reason result)))
    (is (= 2 (:events-processed result)))
    (is (< (:simulated-until result) (:duration result)))))

(deftest generated-seed-can-be-reused-for-exact-replay
  (let [first-run (simulation/simulate (dissoc deterministic-model :seed))
        generated (get-in first-run [:rng :seed])
        replay (simulation/simulate (assoc deterministic-model :seed generated))]
    (is (re-matches #"[0-9a-f]{32}" generated))
    (is (= first-run replay))))

(deftest different-seeds-diverge-for-stochastic-inputs
  (let [stochastic (-> deterministic-model
                       (assoc :duration 5.0)
                       (update-in [:classes 0] dissoc :simulation)
                       (update-in [:classes 0 :demands :cpu] dissoc :simulation))
        first-run (simulation/simulate stochastic)
        second-run (simulation/simulate
                    (assoc stochastic :seed "00000000000000000000000000000002"))]
    (is (not= (:series first-run) (:series second-run)))))

(deftest all-supported-distributions-use-the-external-provider
  (let [rng (random/provider seed)
        samplers (distribution/samplers rng)
        specs [{:distribution :deterministic :value 0.25}
               {:distribution :exponential :mean 0.25}
               {:distribution :uniform :min 0.1 :max 0.4}
               {:distribution :normal :mean 0.25 :stddev 0.05}
               {:distribution :lognormal :mean 0.25 :stddev 0.05}]]
    (doseq [spec specs]
      (is (not (neg? (distribution/sample
                      (distribution/compile-distribution spec :duration)
                      samplers rng 0.0)))))))

(deftest warm-up-preserves-state-but-resets-statistics
  (let [without-warm-up (simulation/simulate deterministic-model)
        with-warm-up (simulation/simulate (assoc deterministic-model :warm-up 1.0))]
    (is (= 1.75 (get-in without-warm-up [:summary :classes :requests :throughput])))
    (is (= 2.0 (get-in with-warm-up [:summary :classes :requests :throughput])))
    (is (= 4 (count (:series with-warm-up))))))

(deftest bucket-boundary-excludes-completion-at-its-end
  (let [boundary-model (-> deterministic-model
                           (assoc :duration 2.0 :sample-period 1.0)
                           (assoc-in [:classes 0 :demands :cpu :service-time] 0.5)
                           (assoc-in [:classes 0 :demands :cpu :simulation :service-time]
                                     {:distribution :deterministic :value 0.5}))
        result (simulation/simulate boundary-model)]
    (is (zero? (get-in result [:series 0 :classes :requests :throughput])))
    (is (pos? (get-in result [:series 1 :classes :requests :throughput])))))

(deftest time-varying-exponential-arrivals-use-integrated-hazard
  (let [spike (-> deterministic-model
                  (assoc :duration 2.0 :sample-period 1.0)
                  (assoc-in [:classes 0 :arrival-rate] 0.0)
                  (assoc-in [:classes 0 :simulation :interarrival]
                            {:distribution :exponential
                             :rate {:curve :keyframes :interpolation :step
                                    :points [[0 0] [1 50]]}}))
        result (simulation/simulate spike)]
    (is (zero? (get-in result [:series 0 :classes :requests :throughput])))
    (is (pos? (get-in result [:series 1 :nodes :cpu :arrival-rate])))))

(deftest dynamic-capacity-is-stepwise-and-nonpreemptive
  (let [model-value (assoc-in deterministic-model [:resources 0 :simulation :servers]
                              {:curve :keyframes :interpolation :step
                               :points [[0 1] [1 0] [2 1]]})
        result (simulation/simulate model-value)]
    (is (zero? (get-in result [:series 1 :classes :requests :throughput])))
    (is (pos? (get-in result [:series 1 :nodes :cpu :queue-length])))
    (is (pos? (get-in result [:series 2 :classes :requests :throughput])))))

(deftest fractional-visits-sample-an-additional-visit
  (let [result (simulation/simulate
                (assoc-in deterministic-model [:classes 0 :demands :cpu :visits] 1.5))
        arrivals (* (:duration result) (get-in result [:summary :nodes :cpu :arrival-rate]))
        completions (* (:duration result)
                       (get-in result [:summary :classes :requests :throughput]))]
    (is (> arrivals completions))
    (is (<= arrivals (* 2.0 (inc completions))))))

(deftest mixed-open-and-closed-classes-contend-in-the-same-queue
  (let [mixed {:plimsoll/schema-version 2
               :id :mixed-simulation
               :duration 2.0 :sample-period 1.0 :seed seed
               :resources [{:id :cpu}]
               :classes
               [{:id :api :type :open :arrival-rate 2.0 :route [:cpu]
                 :simulation {:interarrival {:distribution :deterministic :value 0.5}}
                 :demands {:cpu {:service-time 0.2
                                 :simulation {:service-time {:distribution :deterministic
                                                            :value 0.2}}}}}
                {:id :users :type :closed :customers 1 :think-time 0.3 :route [:cpu]
                 :simulation {:think-time {:distribution :deterministic :value 0.3}}
                 :demands {:cpu {:service-time 0.2
                                 :simulation {:service-time {:distribution :deterministic
                                                            :value 0.2}}}}}]}
        result (simulation/simulate mixed {:view :full})]
    (is (pos? (get-in result [:summary :classes :api :throughput])))
    (is (pos? (get-in result [:summary :classes :users :throughput])))
    (is (= #{:api :users} (set (keys (get-in result [:summary :nodes :cpu :classes])))))))

(deftest population-increase-injects-closed-customers-at-route-entry
  (let [closed {:plimsoll/schema-version 2
                :id :population-change
                :duration 3.0 :sample-period 1.0 :seed seed
                :resources [{:id :cpu}]
                :classes
                [{:id :users :type :closed :customers 1 :think-time 0.0 :route [:cpu]
                  :simulation
                  {:customers {:curve :keyframes :interpolation :step
                               :points [[0 1] [1 3]]}
                   :think-time {:distribution :deterministic :value 0.0}}
                  :demands {:cpu {:service-time 0.25
                                  :simulation {:service-time {:distribution :deterministic
                                                             :value 0.25}}}}}]}
        result (simulation/simulate closed)]
    (is (> (get-in result [:series 1 :classes :users :queue-length])
           (get-in result [:series 0 :classes :users :queue-length])))))

(deftest model-validation-catches-route-and-discrete-curve-errors
  (testing "route membership"
    (let [result (model/prepare-model (assoc-in deterministic-model [:classes 0 :route] []))]
      (is (some #(= :empty-route (:code %)) (:errors result)))))
  (testing "capacity requires stepwise integral values"
    (let [result (model/prepare-model
                  (assoc-in deterministic-model [:resources 0 :simulation :servers]
                            {:curve :keyframes :points [[0 1] [1 2]]}))]
      (is (some #(= :invalid-curve (:code %)) (:errors result))))))

(deftest distribution-curves-are-validated-at-declared-times
  (let [result (model/prepare-model
                (assoc-in deterministic-model
                          [:classes 0 :simulation :interarrival]
                          {:distribution :exponential
                           :rate {:curve :keyframes :interpolation :step
                                  :points [[0 2] [1 -1]]}}))]
    (is (= [:classes 0 :simulation :interarrival]
           (-> result :errors first :path)))
    (is (= :invalid-distribution (-> result :errors first :code)))))

(deftest wall-clock-timeline-is-normalized-and-exported
  (let [model-value (assoc deterministic-model
                           :duration 2.0 :sample-period 1.0
                           :start-time "2026-07-20T08:00:00-05:00"
                           :display-time-zone "America/Chicago"
                           :time-unit :minutes)
        result (simulation/simulate model-value)
        wire (export/wire-result result)
        csv (export/csv-result result)]
    (is (= {:start-time "2026-07-20T13:00:00Z"
            :display-time-zone "America/Chicago"
            :time-unit :minutes
            :seconds-per-unit 60.0}
           (:timeline result)))
    (is (= "2026-07-20T13:01:00Z" (get-in wire [:series 0 :endTime])))
    (is (str/includes? csv "2026-07-20T13:00:00Z"))
    (is (str/includes? csv "2026-07-20T13:01:00Z"))))

(deftest invalid-wall-clock-fields-have-structured-paths
  (let [zone-result (model/prepare-model
                     (assoc deterministic-model :display-time-zone "Mars/Olympus"))
        time-result (model/prepare-model
                     (assoc deterministic-model :start-time "Monday morning"))]
    (is (= [:display-time-zone] (-> zone-result :errors first :path)))
    (is (= :invalid-time-zone (-> zone-result :errors first :code)))
    (is (= [:start-time] (-> time-result :errors first :path)))
    (is (= :invalid-start-time (-> time-result :errors first :code)))))

(deftest cancellation-is-reported-structurally
  (let [data (try
               (simulation/simulate deterministic-model {:cancelled? (constantly true)})
               nil
               (catch clojure.lang.ExceptionInfo error (ex-data error)))]
    (is (= :cancelled (:code data)))))

(deftest runtime-curve-failures-include-path-and-time
  (let [model-value (assoc-in deterministic-model
                              [:classes 0 :demands :cpu :simulation :visits]
                              (fn [time] (if (< time 0.75) 1.0 -1.0)))
        data (try
               (simulation/simulate model-value)
               nil
               (catch clojure.lang.ExceptionInfo error (ex-data error)))]
    (is (= :invalid-runtime-value (:code data)))
    (is (= [:classes :requests :demands :cpu :simulation :visits] (:path data)))
    (is (>= (:time data) 0.75))))

(deftest simulation-cli-has-distinct-input-and-run-failure-contracts
  (is (= 2 (:exit-code (runner/execute []))))
  (let [failure (runner/execute
                 ["--model" "examples/checkout-platform.edn"
                  "--duration" "1" "--sample-period" "0.5"
                  "--seed" "00000000000000000000000000000000"])]
    (is (= 3 (:exit-code failure)))
    (is (str/includes? (:output failure) "\"valid\":false"))
    (is (str/includes? (:output failure) "\"errors\""))))

(deftest simulation-cli-parses-wall-clock-overrides
  (let [options (runner/parse-cli
                 ["--model" "model.edn"
                  "--start-time" "2026-07-20T13:00:00Z"
                  "--display-time-zone" "America/Chicago"
                  "--time-unit" "minutes"])]
    (is (= "2026-07-20T13:00:00Z" (:start-time options)))
    (is (= "America/Chicago" (:display-time-zone options)))
    (is (= :minutes (:time-unit options)))))

(deftest simulation-cli-parses-replication-precision-and-budget-controls
  (let [options (runner/parse-cli
                 ["--model" "model.edn" "--replications" "12"
                  "--min-replications" "4" "--threads" "3"
                  "--confidence" "0.95" "--relative-error" "0.05"
                  "--max-events" "100000" "--max-wall-time-ms" "2500"])]
    (is (= 12 (:replications options)))
    (is (= 4 (:min-replications options)))
    (is (= 3 (:threads options)))
    (is (= 0.95 (:confidence options)))
    (is (= 0.05 (:relative-error options)))
    (is (= 100000 (:max-events options)))
    (is (= 2500.0 (:max-wall-time-ms options)))))

(deftest simulation-cli-filters-full-node-class-curves
  (let [run (runner/execute
             ["--model" "examples/hospital-records-system.edn"
              "--duration" "0.5" "--sample-period" "0.5"
              "--seed" seed "--view" "full" "--class" "lab-results"])]
    (is (= 0 (:exit-code run)))
    (is (str/includes? (:output run) "lab-results"))
    (is (not (str/includes? (:output run) "clinicians")))))

(deftest csv-and-png-exports-carry-run-identity
  (let [result (simulation/simulate deterministic-model)
        csv (export/csv-result result)
        file (doto (File/createTempFile "plimsoll-simulation-" ".png") .deleteOnExit)]
    (is (str/includes? csv "model,seed,bucket_start"))
    (is (str/includes? csv seed))
    (export/write-png! result file)
    (is (> (.length file) 1000))
    (is (some? (ImageIO/read file)))
    (let [png-text (String. (Files/readAllBytes (.toPath file))
                            StandardCharsets/ISO_8859_1)]
      (is (str/includes? png-text seed))
      (is (str/includes? png-text "sample-period")))))
