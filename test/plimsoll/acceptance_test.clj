(ns plimsoll.acceptance-test
  (:require [plimsoll.acceptance :as acceptance]
            [plimsoll.model :as model]
            [clojure.test :refer [deftest is]]))

(deftest compares-numerical-leaves
  (let [example {:id :smoke
                 :model {:plimsoll/schema-version 2
                         :id :mm1
                         :resources [{:id :cpu :servers 1 :kind :queue}]
                         :classes [{:id :web
                                    :type :open
                                    :arrival-rate 2.0
                                    :route [:cpu]
                                    :demands {:cpu 0.1}}]}
                 :expected {:classes {:web {:throughput 2.0
                                             :response-time 0.125}}
                            :nodes {:cpu {:utilization 0.2}}}}
        result (acceptance/compare-example example)]
    (is (:passed? result))
    (is (= 3 (:checks result)))))

(deftest reports-mismatches
  (let [example {:id :bad-mm1
                 :model {:plimsoll/schema-version 2
                         :id :mm1
                         :resources [{:id :cpu :servers 1 :kind :queue}]
                         :classes [{:id :web
                                    :type :open
                                    :arrival-rate 2.0
                                    :route [:cpu]
                                    :demands {:cpu 0.1}}]}
                 :expected {:classes {:web {:throughput 3.0}}}
                 :tolerance {:absolute 1.0e-9 :relative 1.0e-9}}
        result (acceptance/compare-example example)]
    (is (false? (:passed? result)))
    (is (= [[:classes :web :throughput]]
           (mapv :path (:failures result))))))

(deftest builds-loop-heavy-catalog-models
  (let [db (acceptance/build-catalog-model
            {:kind :dbcluster
             :users 800
             :think 10.0
             :sfep 0.10
             :sbep 0.60
             :sdsu 1.20
             :nfep 15
             :nbep 50
             :ndsu 100})
        disk (acceptance/build-catalog-model
              {:kind :diskoptim
               :fast-fraction 0.75
               :io-rate (/ 1.0 0.006)
               :fast-service 0.005
               :slow-service 0.015})]
    (is (= 165 (count (:resources db))))
    (is (= 1 (count (:classes db))))
    (is (= 2 (count (:resources disk))))
    (is (= 2 (count (:classes disk))))))

(deftest literal-catalog-models-use-the-schema-v2-contract
  (let [catalog (acceptance/read-catalog "test/fixtures/pdq_catalog.edn")
        literal-models (keep :model (:examples catalog))]
    (is (seq literal-models))
    (is (every? #(-> % model/prepare-model :valid?) literal-models))))
