(ns plimsoll.otel-test
  (:require [plimsoll.discovery :as discovery]
            [plimsoll.model :as model]
            [plimsoll.otel :as otel]
            [plimsoll.runner :as runner]
            [plimsoll.study :as study]
            [plimsoll.study-test :refer [with-temp-study]]
            [clojure.test :refer [deftest is testing]]))

(defn- decision [target value]
  {:target target :disposition :accepted :value value
   :rationale "Fixture evidence confirmed"})

(defn- complete-decisions [discovery]
  (vec
   (concat
    (mapcat
     (fn [resource]
       [(decision {:entity :resource :id (:id resource) :field :included} true)
        (decision {:entity :resource :id (:id resource) :field :kind} :queue)
        (decision {:entity :resource :id (:id resource) :field :servers}
                  (:servers resource))])
     (:resources discovery))
    (mapcat
     (fn [workload]
       (concat
        [(decision {:entity :workload :id (:id workload) :field :included} true)
         (decision {:entity :workload :id (:id workload) :field :type} :open)
         (decision {:entity :workload :id (:id workload) :field :arrival-rate}
                   (:arrival-rate workload))
         (decision {:entity :workload :id (:id workload) :field :route}
                   (:route workload))]
        (mapcat
         (fn [[resource demand]]
           [(decision {:entity :workload :id (:id workload)
                       :resource resource :field :visits}
                      (:visits demand))
            (decision {:entity :workload :id (:id workload)
                       :resource resource :field :service-time}
                      (:service-time demand))])
         (:demands workload))))
     (:workloads discovery)))))

(deftest any-values-cover-otel-scalar-and-aggregate-types
  (is (= 12 (otel/decode-any-value {"intValue" "12"})))
  (is (= ["a" true]
         (otel/decode-any-value
          {"arrayValue" {"values" [{"stringValue" "a"}
                                    {"boolValue" true}]}})))
  (is (= {"region" "us"}
         (otel/decode-any-value
          {"kvlistValue" {"values" [{"key" "region"
                                      "value" {"stringValue" "us"}}]}}))))

(deftest metric-decoding-and-counter-correction-cover-histograms-and-resets
  (let [points (otel/metric-object-points
                {"resourceMetrics"
                 [{"resource" {"attributes" []}
                   "scopeMetrics"
                   [{"metrics"
                     [{"name" "request.duration"
                       "unit" "s"
                       "histogram"
                       {"aggregationTemporality"
                        "AGGREGATION_TEMPORALITY_DELTA"
                        "dataPoints"
                        [{"timeUnixNano" "10" "count" "3"}]}}]}]}]})
        cumulative [{:time-nanos 1 :value 10.0}
                    {:time-nanos 2 :value 3.0}
                    {:time-nanos 3 :value 8.0}]]
    (is (= :histogram (:metric-type (first points))))
    (is (= 3.0 (:value (first points))))
    (is (= 8.0 (#'plimsoll.otel/counter-delta cumulative {})))
    (is (= 1 (#'plimsoll.otel/counter-reset-count cumulative)))))

(deftest otel-import-review-and-baseline-are-reproducible
  (with-temp-study
    (fn [root]
      (study/init-study! root "checkout-telemetry" "Checkout telemetry")
      (let [result (otel/import! root
                                 "test/fixtures/otel/traces.jsonl"
                                 "test/fixtures/otel/metrics.jsonl"
                                 "test/fixtures/otel/mapping.edn")
            discovery-data (discovery/current-discovery root)
            workload (first (:workloads discovery-data))]
        (is (= 2 (:resources result)))
        (is (= 1 (:workloads result)))
        (is (= 2.0 (:arrival-rate workload)))
        (is (= ["checkout-api" "orders-db"] (:route workload)))
        (is (= 1.0 (get-in workload [:demands "checkout-api" :visits])))
        (is (= 0.1 (get-in workload
                           [:demands "checkout-api" :service-time])))
        (is (= 0.2 (get-in workload
                           [:demands "orders-db" :service-time])))
        (let [revision (:revision (study/read-manifest root))
              _ (discovery/save-review! root revision
                                        (complete-decisions discovery-data))
              ready (discovery/readiness discovery-data
                                         (discovery/current-assumptions root))
              accepted (discovery/accept-baseline!
                        root (:revision (study/read-manifest root)))
              model-descriptor (study/active-artifact root :model)
              baseline (study/read-artifact root model-descriptor)]
          (is (:ready ready))
          (is (true? (:valid (:result accepted))))
          (is (true? (:stable (:result accepted))))
          (is (true? (:valid? (model/prepare-model baseline))))
          (is (true? (:valid (runner/solve-model baseline))))
          (is (= :seconds (:time-unit baseline)))
          (is (= "models/baseline-v001.edn" (:path model-descriptor)))
          (let [second (discovery/accept-baseline!
                        root (:revision (study/read-manifest root)))]
            (is (= "baseline-002" (:model second)))
            (is (= "models/baseline-v002.edn"
                   (:path (study/active-artifact root :model)))))
          (is (true? (:valid (study/validate-study root)))))))))

(deftest signal-files-are-not-interchangeable
  (with-temp-study
    (fn [root]
      (study/init-study! root "wrong-signal" nil)
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo #"resourceSpans"
           (otel/import! root
                         "test/fixtures/otel/metrics.jsonl"
                         "test/fixtures/otel/metrics.jsonl"
                         "test/fixtures/otel/mapping.edn"))))))
