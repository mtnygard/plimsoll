(ns plimsoll.runner-test
  (:require [plimsoll.json :as json]
            [plimsoll.runner :as runner]
            [clojure.edn :as edn]
            [clojure.test :refer [deftest is testing]])
  (:import [java.io StringReader]))

(defn- execute-edn
  ([args] (execute-edn args (StringReader. "")))
  ([args reader]
   (let [result (runner/execute (concat args ["--format" "edn"]) reader)]
     (update result :output edn/read-string))))

(deftest deterministic-json-sorts-map-keys
  (is (= "{\"a\":1,\"b\":2}" (json/encode {:b 2 :a 1}))))

(deftest dependency-free-json-codec-decodes-otel-shaped-values
  (is (= {"resourceSpans" [{"resource" {"attributes" []}}]
          "sampled" true
          "count" 12}
         (json/decode
          "{\"resourceSpans\":[{\"resource\":{\"attributes\":[]}}],\"sampled\":true,\"count\":12}")))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Trailing"
                        (json/decode "{} false"))))

(deftest templates-are-versioned-models
  (doseq [template ["open" "closed" "mixed" "msc"]]
    (testing template
      (let [{:keys [exit-code output]}
            (execute-edn ["--template" template])]
        (is (zero? exit-code))
        (is (= 3 (:plimsoll/schema-version output)))
        (is (= :queueing (:model/type output)))
        (is (seq (:resources output)))
        (is (seq (:classes output)))))))

(deftest every-published-example-passes-structured-validation
  (doseq [path ["examples/checkout-platform.edn"
                "examples/product-page-cache-fanout.edn"
                "examples/flash-sale-overload.edn"
                "examples/warehouse-handhelds.edn"
                "examples/machine-repair-shop.edn"
                "examples/load-test-thread-pool.edn"
                "examples/hospital-records-system.edn"
                "examples/multitier-travel-search.edn"]]
    (testing path
      (let [result (execute-edn ["--model" path "--validate"])]
        (is (zero? (:exit-code result)))
        (is (true? (get-in result [:output :valid])))
        (is (= 3 (get-in result [:output :schemaVersion])))))))

(deftest summary-and-full-views-are-structured
  (let [summary (execute-edn ["--model" "examples/checkout-platform.edn"])
        full (execute-edn ["--model" "examples/checkout-platform.edn"
                           "--view" "full"])]
    (is (zero? (:exit-code summary)))
    (is (= "open-queueing-network" (get-in summary [:output :method])))
    (is (true? (get-in summary [:output :checks :passed])))
    (is (not (contains? (:output summary) :nodes)))
    (is (contains? (:nodes (:output full)) "database"))))

(deftest stdin-models-are-supported
  (let [input (StringReader.
               "{:plimsoll/schema-version 2 :id :stdin :resources [{:id :cpu}] :classes [{:id :work :type :open :arrival-rate 2.0 :route [:cpu] :demands {:cpu 0.1}}]}")
        result (execute-edn ["--model" "-"] input)]
    (is (zero? (:exit-code result)))
    (is (= "stdin" (get-in result [:output :model])))))

(deftest validate-returns-all-structured-errors
  (let [input (StringReader.
               "{:plimsoll/schema-version 2 :id :bad :resources [{:id :cpu :servers 0}] :classes []}")
        result (execute-edn ["--model" "-" "--validate"] input)
        codes (set (map :code (get-in result [:output :errors])))]
    (is (= 2 (:exit-code result)))
    (is (false? (get-in result [:output :valid])))
    (is (contains? codes :invalid-server-count))
    (is (contains? codes :empty-collection))))

(deftest unstable-model-is-a-result-unless-stability-is-required
  (let [normal (execute-edn ["--model" "examples/flash-sale-overload.edn"])
        gated (execute-edn ["--model" "examples/flash-sale-overload.edn"
                            "--require-stable"])
        warning-codes (set (map :code (get-in normal [:output :warnings])))]
    (is (zero? (:exit-code normal)))
    (is (false? (get-in normal [:output :stable])))
    (is (contains? warning-codes :unstable-model))
    (is (contains? warning-codes :saturated-resource))
    (is (= 4 (:exit-code gated)))
    (is (= :stability-required
           (get-in gated [:output :checks :failures 0 :code])))))

(deftest exactness-and-numeric-predicates-gate-results
  (let [approximate (execute-edn ["--model" "examples/machine-repair-shop.edn"
                                  "--require-exact"])
        utilization (execute-edn ["--model" "examples/checkout-platform.edn"
                                  "--max-utilization-per-server" "0.10"])
        response (execute-edn ["--model" "examples/checkout-platform.edn"
                               "--max-response-time" "requests=0.010"])
        throughput (execute-edn ["--model" "examples/checkout-platform.edn"
                                 "--min-throughput" "requests=36"])]
    (is (= 4 (:exit-code approximate)))
    (is (= :exact-solver-required
           (get-in approximate [:output :checks :failures 0 :code])))
    (is (= 4 (:exit-code utilization)))
    (is (= 4 (:exit-code response)))
    (is (= 4 (:exit-code throughput)))))

(deftest display-and-approximation-warnings-are-exposed
  (let [fanout (execute-edn ["--model" "examples/product-page-cache-fanout.edn"])
        mixed (execute-edn ["--model" "examples/hospital-records-system.edn"])
        fanout-codes (set (map :code (get-in fanout [:output :warnings])))
        mixed-codes (set (map :code (get-in mixed [:output :warnings])))]
    (is (contains? fanout-codes :parallel-branches-summed))
    (is (contains? mixed-codes :approximate-solver))))
