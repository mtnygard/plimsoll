(ns cljpdq.gui-test
  (:require [cljpdq.core :as pdq]
            [cljpdq.gui :as gui]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import [java.net URI]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers
            HttpResponse$BodyHandlers]))

(deftest external-edn-models-get-dsl-defaults
  (let [model (gui/read-model "examples/checkout-platform.edn")]
    (is (= :checkout-platform (:id model)))
    (is (= {:id :api-gateway :servers 1 :kind :queue}
           (first (:resources model))))
    (is (:stable? (pdq/solve model)))))

(deftest cache-and-fanout-example-has-expected-traffic-shape
  (let [model (gui/read-model "examples/product-page-cache-fanout.edn")
        solution (pdq/solve model)
        graph (gui/graph-data model solution)]
    (is (= 500.0 (get-in solution [:nodes :edge-cache :arrival-rate])))
    (is (= 600.0 (get-in solution [:nodes :recommendation-shards :arrival-rate])))
    (is (nil? (get-in solution [:nodes :web-api :classes :cache-hits])))
    (is (= 2 (count (:workloads graph))))
    (is (= 7 (count (:edges graph))))
    (is (= 4 (count (filter #(= "web-api" (:source %)) (:edges graph)))))
    (is (= #{"edge-cache"}
           (set (map :target (filter #(str/starts-with? (:id %) "workload-entry-")
                                    (:edges graph))))))
    (is (:stable? solution))))

(deftest hospital-workloads-have-distinct-sources-and-entry-stations
  (let [model (gui/read-model "examples/hospital-records-system.edn")
        graph (gui/graph-data model (pdq/solve model))
        workloads (into {} (map (juxt :classId identity) (:workloads graph)))
        source-edges (filter #(str/starts-with? (:id %) "workload-entry-")
                             (:edges graph))]
    (is (= "open" (get-in workloads ["lab-results" :workloadType])))
    (is (= 12.0 (get-in workloads ["lab-results" :arrivalRate])))
    (is (= "closed" (get-in workloads ["clinicians" :workloadType])))
    (is (= 15 (get-in workloads ["clinicians" :customers])))
    (is (= #{"records-application"} (set (map :target source-edges))))
    (is (= 1 (count (filter :closed (:edges graph)))))))

(deftest overload-example-saturates-payment-layer
  (let [model (gui/read-model "examples/flash-sale-overload.edn")
        solution (pdq/solve model)
        graph (gui/graph-data model solution)
        payment (some #(when (= "payment" (:id %)) %) (:nodes graph))]
    (is (false? (:stable? solution)))
    (is (= 1.25 (get-in solution [:nodes :payment :utilization-per-server])))
    (is (:saturated payment))
    (is (nil? (get-in payment [:metrics :queueLength])))))

(deftest editable-parameters-preserve-shape-and-drive-sla-feedback
  (let [model (pdq/model :editable
                         [(pdq/resource :cpu)]
                         [(assoc (pdq/open-class :web 2.0 {:cpu 0.1})
                                 :response-time-sla 0.2)])
        before (gui/graph-data model (pdq/solve model))
        parameters (-> (:parameters before)
                       (assoc-in [:resources 0 :servers] 2)
                       (assoc-in [:classes 0 :arrivalRate] 9.0)
                       (assoc-in [:classes 0 :responseTimeSla] 0.11)
                       (assoc-in [:classes 0 :demands 0 :serviceTime] 0.1))
        updated (gui/apply-parameters model parameters)
        after (gui/graph-data updated (pdq/solve updated))]
    (is (true? (get-in before [:classes 0 :slaMet])))
    (is (= [:cpu] (mapv :id (:resources updated))))
    (is (= [:web] (mapv :id (:classes updated))))
    (is (= 2 (get-in updated [:resources 0 :servers])))
    (is (= 9.0 (get-in updated [:classes 0 :arrival-rate])))
    (is (= 0.11 (get-in updated [:classes 0 :response-time-sla])))
    (is (false? (get-in after [:classes 0 :slaMet])))))

(deftest documented-examples-cover-every-solver-method
  (doseq [[path expected-method expected-approximate]
          [["examples/checkout-platform.edn"
            :open-queueing-network nil]
           ["examples/warehouse-handhelds.edn"
            :closed-multiclass-mva false]
           ["examples/machine-repair-shop.edn"
            :closed-multiclass-mva-approx true]
           ["examples/load-test-thread-pool.edn"
            :closed-single-msc-fesc false]
           ["examples/hospital-records-system.edn"
            :mixed-open-closed-mva-approx true]]]
    (testing path
      (let [solution (pdq/solve (gui/read-model path))]
        (is (= expected-method (:method solution)))
        (is (= expected-approximate (:approximate? solution)))
        (is (:stable? solution))))))

(deftest standalone-cli-parsing
  (is (= {:host "0.0.0.0" :port 9090 :model-path "outside/model.edn"}
         (gui/parse-cli ["outside/model.edn" "--port" "9090" "--host" "0.0.0.0"])))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Port must"
                        (gui/parse-cli ["--port" "not-a-port"]))))

(def test-model
  (pdq/model :test-network
             [(pdq/resource :cpu)
              (pdq/resource :database)
              (pdq/resource :think {:kind :delay})]
             [(pdq/closed-class :users 3 2.0
                                {:cpu 0.1 :database 0.2 :think 0.5})]))

(deftest graph-projection-keeps-shape-and-adds-results
  (let [before (gui/graph-data test-model)
        after (gui/graph-data test-model (pdq/solve test-model))]
    (is (= (mapv :id (:nodes before)) (mapv :id (:nodes after))))
    (is (= (:edges before) (:edges after)))
    (is (= 3 (count (:nodes before))))
    (is (= 1 (count (:workloads before))))
    (is (= 4 (count (:edges before))))
    (is (nil? (:metrics (first (:nodes before)))))
    (is (number? (get-in after [:nodes 0 :metrics :utilization])))))

(deftest server-exposes-model-and-solve-endpoints
  (let [{:keys [url stop]} (gui/start! test-model {:port 0})
        client (HttpClient/newHttpClient)
        get-request (-> (HttpRequest/newBuilder (URI/create (str url "/api/model")))
                        (.GET)
                        (.build))
        solve-request (-> (HttpRequest/newBuilder (URI/create (str url "/api/solve")))
                          (.POST (HttpRequest$BodyPublishers/noBody))
                          (.build))
        edit-request (-> (HttpRequest/newBuilder (URI/create (str url "/api/solve")))
                         (.header "Content-Type" "application/edn")
                         (.POST (HttpRequest$BodyPublishers/ofString
                                 "{:resources [{:id \"cpu\" :servers 2}] :classes []}"))
                          (.build))]
    (try
      (let [model-response (.send client get-request (HttpResponse$BodyHandlers/ofString))
            solve-response (.send client solve-request (HttpResponse$BodyHandlers/ofString))
            edit-response (.send client edit-request (HttpResponse$BodyHandlers/ofString))]
        (is (= 200 (.statusCode model-response)))
        (is (re-find #"test-network" (.body model-response)))
        (is (= 200 (.statusCode solve-response)))
        (is (re-find #"closed-multiclass-mva" (.body solve-response)))
        (is (re-find #"utilization" (.body solve-response)))
        (is (= 200 (.statusCode edit-response)))
        (is (re-find #"\"servers\":2" (.body edit-response))))
      (finally (stop)))))
