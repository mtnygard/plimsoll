(ns plimsoll.layered-solver-test
  (:require [clojure.test :refer [deftest is]]
            [plimsoll.layered-solver :as solver]
            [plimsoll.model :as model]))

(def fixture "test/fixtures/performance/layered-forwarding.edn")

(deftest forwarding-chain-converges-to-the-execution-bottleneck
  (let [model-value (:model (model/read-model fixture))
        result (solver/solve model-value)
        throughput (get-in result [:classes :clients :throughput])]
    (is (:converged? result))
    (is (:stable? result))
    (is (:approximate? result))
    (is (= :layered-fixed-point (:method result)))
    (is (= 0.98 (get-in result [:nodes :web-cpu :utilization-per-server])))
    (is (= 3920.0 throughput))
    (is (= 64.0 (get-in result [:classes :clients :queue-length])))
    (is (> (get-in result [:entries :web/handle :holding-time])
           (get-in result [:entries :broker/in :holding-time])))))

(deftest overloaded-open-layered-workload-is-structurally-unstable
  (let [base (:model (model/read-model fixture))
        open-model (-> base
                       (assoc :workloads [{:id :requests :type :open
                                           :arrival-rate 5000.0
                                           :entry :web/handle}]))
        result (solver/solve open-model)]
    (is (false? (:stable? result)))
    (is (some :saturated? (vals (:nodes result))))))
