(ns plimsoll.performance-test
  (:require [clojure.test :refer [deftest is]]
            [plimsoll.model :as model]
            [plimsoll.simulation :as simulation]))

(def performance-fixtures
  ["test/fixtures/performance/layered-forwarding.edn"
   "test/fixtures/performance/layered-depth-10.edn"])

(deftest performance-fixtures-are-valid-schema-v3-models
  (doseq [path performance-fixtures]
    (let [prepared (model/read-model path)]
      (is (:valid? prepared) (str path " " (:errors prepared)))
      (is (= 3 (get-in prepared [:model :plimsoll/schema-version])))
      (is (= :layered (get-in prepared [:model :model/type]))))))

(deftest work-counters-name-the-algorithmic-guardrails
  ;; Stable names let CI compare work rather than relying only on wall time.
  (let [model-value (:model (model/read-model (first performance-fixtures)))
        result (simulation/simulate
                (assoc model-value :duration 0.01 :sample-period 0.01))
        events (:events-processed result)
        work (:engine-work result)]
    (is (= #{:events-popped :events-pushed :queue-operations
             :task-dispatches :resource-dispatches :metric-state-updates
             :activations-created :activations-reused}
           (set (keys work))))
    (is (<= (:metric-state-updates work) (* 5 events)))
    (is (<= (:task-dispatches work) (* 2 events)))
    (is (<= (:resource-dispatches work) (* 2 events)))
    (is (< (:activations-created work) (:activations-reused work)))))
