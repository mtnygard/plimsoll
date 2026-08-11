(ns plimsoll.model-test
  (:require [plimsoll.model :as model]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]])
  (:import [java.io StringReader]))

(def minimal-model
  {:plimsoll/schema-version 2
   :id :minimal
   :resources [{:id :cpu}]
   :classes [{:id :requests :type :open :arrival-rate 2.0
              :route [:cpu]
              :demands {:cpu 0.1}}]})

(def minimal-v3-model
  (assoc minimal-model :plimsoll/schema-version 3))

(def minimal-layered-model
  {:plimsoll/schema-version 3
   :model/type :layered
   :id :nested
   :resources [{:id :web-cpu :servers 2}
               {:id :database}]
   :tasks
   [{:id :web
     :multiplicity 4
     :host :web-cpu
     :entries
     [{:id :web/handle
       :activities
       [{:id :accept :service-time 0.01}
        {:id :query :call {:type :synchronous
                           :destination :database/query}}
        {:id :respond :service-time 0.01}]}]}
    {:id :database-task
     :host :database
     :entries
     [{:id :database/query
       :activities [{:id :execute :service-time 0.05}]}]}]
   :workloads
   [{:id :bff :type :closed :customers 8 :think-time 0.0
     :entry :web/handle}]})

(deftest published-schema-is-readable-and-versioned
  (let [schema (-> "plimsoll/model-schema-v3.edn" io/resource slurp edn/read-string)]
    (is (= :plimsoll/model (:schema schema)))
    (is (= model/schema-version (:schema-version schema)))))

(deftest schema-v2-remains-readable-and-v3-is-canonical
  (is (:valid? (model/prepare-model minimal-model)))
  (let [prepared (model/prepare-model minimal-v3-model)]
    (is (:valid? prepared))
    (is (= :queueing (get-in prepared [:model :model/type])))))

(deftest layered-models-validate-and-normalize
  (let [prepared (model/prepare-model minimal-layered-model)]
    (is (:valid? prepared))
    (is (= 1 (get-in prepared [:model :tasks 1 :multiplicity])))
    (is (= 1.0 (get-in prepared [:model :tasks 0 :entries 0
                                 :activities 1 :call :visits])))))

(deftest layered-model-validation-covers-references-and-blocking-cycles
  (testing "unknown call entry"
    (let [prepared (model/prepare-model
                    (assoc-in minimal-layered-model
                              [:tasks 0 :entries 0 :activities 1 :call :destination]
                              :missing/entry))]
      (is (some #(= :unknown-entry (:code %)) (:errors prepared)))))
  (testing "blocking cycle"
    (let [cyclic (-> minimal-layered-model
                     (assoc-in [:tasks 1 :entries 0 :activities 0 :call]
                               {:type :synchronous :destination :web/handle}))
          prepared (model/prepare-model cyclic)]
      (is (some #(= :blocking-call-cycle (:code %)) (:errors prepared))))))

(deftest valid-models-are-normalized
  (let [result (model/prepare-model minimal-model)]
    (is (:valid? result))
    (is (= 1 (get-in result [:model :resources 0 :servers])))
    (is (= :queue (get-in result [:model :resources 0 :kind])))))

(deftest validation-errors-have-stable-paths-and-codes
  (let [result (model/prepare-model
                {:plimsoll/schema-version 2
                 :id :broken
                 :resources [{:id :cpu :servers 0}]
                 :classes [{:id :requests :type :open :arrival-rate -1
                            :route [:missing]
                            :demands {:missing {:visits -2}}}]})
        errors (set (map (juxt :path :code) (:errors result)))]
    (is (false? (:valid? result)))
    (is (contains? errors [[:resources 0 :servers] :invalid-server-count]))
    (is (contains? errors [[:classes 0 :arrival-rate] :invalid-arrival-rate]))
    (is (contains? errors [[:classes 0 :demands :missing] :unknown-resource]))
    (is (contains? errors [[:classes 0 :demands :missing :service-time]
                           :missing-required-field]))
    (is (contains? errors [[:classes 0 :demands :missing :visits]
                           :invalid-visits]))))

(deftest class-specific-fields-are-enforced
  (let [open-result (model/prepare-model
                     (assoc-in minimal-model [:classes 0 :customers] 2))
        closed-result (model/prepare-model
                       (-> minimal-model
                           (assoc-in [:classes 0 :type] :closed)
                           (assoc-in [:classes 0 :customers] 2)))]
    (is (= :field-not-allowed (-> open-result :errors first :code)))
    (is (some #(and (= [:classes 0 :arrival-rate] (:path %))
                    (= :field-not-allowed (:code %)))
              (:errors closed-result)))))

(deftest msc-shape-is-valid-for-simulation-even-when-analytic-shape-is-unsupported
  (let [result (model/prepare-model
                {:plimsoll/schema-version 2
                 :id :general-msc
                 :resources [{:id :threads :kind :msc :servers 4}
                             {:id :database}]
                 :classes [{:id :users :type :closed :customers 4
                            :route [:threads :database]
                            :demands {:threads 0.1 :database 0.05}}]})]
    (is (:valid? result))))

(deftest schema-version-is-checked
  (let [result (model/prepare-model
                (assoc minimal-model :plimsoll/schema-version 99))]
    (is (false? (:valid? result)))
    (is (= :unsupported-schema-version (-> result :errors first :code)))))

(deftest sanity-warnings-cover-unused-and-display-only-structure
  (let [result (model/prepare-model
                {:plimsoll/schema-version 2
                 :id :warnings
                 :resources [{:id :entry} {:id :unused} {:id :left} {:id :right}]
                 :edges [{:source :entry :target :left :class-id :requests}
                         {:source :entry :target :right :class-id :requests}
                         {:source :left :target :right :class-id :unknown}]
                 :classes [{:id :requests :type :open :arrival-rate 1.0
                            :route [:entry :left :right]
                            :demands {:entry 0.1 :left 0.1 :right 0.1}}]})
        codes (set (map :code (:warnings result)))]
    (is (:valid? result))
    (is (contains? codes :unused-resource))
    (is (contains? codes :unknown-edge-class))
    (is (contains? codes :parallel-branches-summed))))

(deftest reader-rejects-empty-and-multiple-values
  (testing "empty"
    (is (= :empty-model
           (-> (model/read-model "-" (StringReader. "")) :errors first :code))))
  (testing "multiple forms"
    (is (= :multiple-edn-values
           (-> (model/read-model "-" (StringReader. "{} {}"))
               :errors first :code)))))
