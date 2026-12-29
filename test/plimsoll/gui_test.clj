(ns plimsoll.gui-test
  (:require [plimsoll.core :as pdq]
            [plimsoll.gui :as gui]
            [plimsoll.json :as json]
            [plimsoll.model :as model]
            [plimsoll.simulation :as simulation]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import [java.net URI]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers
            HttpResponse$BodyHandlers]
           [java.util.concurrent CountDownLatch TimeUnit]))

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

(deftest layered-example-projects-task-resource-and-call-topology
  (let [model (gui/read-model "examples/multitier-travel-search.edn")
        solution (pdq/solve model)
        graph (gui/graph-data model solution)
        edge-task (some #(when (= "edge-handlers" (:id %)) %) (:nodes graph))
        workload-edge (some #(when (= "workload-entry-mobile-sessions" (:id %)) %)
                            (:edges graph))]
    (is (= "layered" (get-in graph [:model :type])))
    (is (= "layered-fixed-point" (get-in graph [:model :method])))
    (is (= 18 (count (:nodes graph))))
    (is (= "task" (:kind edge-task)))
    (is (= 96 (:servers edge-task)))
    (is (number? (get-in edge-task [:metrics :utilizationPerServer])))
    (is (= "edge-handlers" (:target workload-edge)))
    (is (some #(and (= "search-handlers" (:source %))
                    (= "pricing-handlers" (:target %))
                    (= "synchronous" (:label %)))
              (:edges graph)))))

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
                        (gui/parse-cli ["--port" "not-a-port"])))
  (is (= "studies/checkout"
         (:study-path (gui/parse-cli ["--study" "studies/checkout"]))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"mutually exclusive"
                        (gui/parse-cli ["--model" "model.edn"
                                        "--study" "study"])))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"loopback"
                        (gui/start-study! "missing-study"
                                          {:host "0.0.0.0" :port 0}))))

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

(deftest graph-projection-carries-optional-wall-clock-settings
  (let [graph (gui/graph-data
               (assoc test-model
                      :start-time "2026-07-20T13:00:00Z"
                      :display-time-zone "America/Chicago"
                      :time-unit :minutes))]
    (is (= "2026-07-20T13:00:00Z" (get-in graph [:simulation :startTime])))
    (is (= "America/Chicago" (get-in graph [:simulation :displayTimeZone])))
    (is (= "minutes" (get-in graph [:simulation :timeUnit])))))

(deftest browser-assets-contain-playback-and-topology-projection-hooks
  (let [html (slurp (io/resource "public/index.html"))
        javascript (slurp (io/resource "public/app.js"))]
    (is (str/includes? html "simulation-scrubber"))
    (is (str/includes? html "simulation-playback-time"))
    (is (str/includes? javascript "setSimulationPlayhead"))
    (is (str/includes? javascript "renderTopologySimulationFrame"))))

(defn- model-request [client url method path & [body revision]]
  (let [builder (HttpRequest/newBuilder (URI/create (str url path)))]
    (when revision (.header builder "X-Plimsoll-Revision" revision))
    (.send client
           (-> builder
               (.header "Content-Type" "application/edn")
               (.method method (if body (HttpRequest$BodyPublishers/ofString body)
                                   (HttpRequest$BodyPublishers/noBody)))
               (.build))
           (HttpResponse$BodyHandlers/ofString))))

(defn- downloaded-model [response]
  (is (= 200 (.statusCode response)))
  (is (str/starts-with? (.orElse (.firstValue (.headers response) "Content-Type") "")
                        "application/edn"))
  (is (str/starts-with? (.orElse (.firstValue (.headers response) "Content-Disposition") "")
                        "attachment;"))
  (let [result (model/read-model "-" (java.io.StringReader. (.body response)))]
    (is (:valid? result) (pr-str (:errors result)))
    (:model result)))

(deftest workbench-model-files-round-trip
  (let [{:keys [url stop]} (gui/start! (gui/demo-model) {:port 0})
        request (partial model-request (HttpClient/newHttpClient) url)
        current #(downloaded-model (request "GET" "/api/model.edn"))]
    (try
      (let [starter (request "GET" "/api/starter.edn")
            template (downloaded-model starter)
            solved (.body (request "POST" "/api/solve"))
            revision (get (json/decode solved) "revision")]
        (is (str/includes? (.body starter) ";;"))
        (is (:stable? (pdq/solve template)))
        (is (= (gui/demo-model) (current)))
        (testing "a rejected upload preserves the model and its solution"
          (doseq [invalid ["" "{" "{:id :missing}" "#=(+ 1 2)" (str (.body starter) " {}")]]
            (let [response (request "PUT" "/api/model" invalid)]
              (is (= 400 (.statusCode response)))
              (is (seq (get (json/decode (.body response)) "errors")))))
          (is (= solved (.body (request "GET" "/api/model")))))
        (testing "opening a valid model clears results and invalidates older tabs"
          (let [response (request "PUT" "/api/model" (.body starter) revision)]
            (is (= 200 (.statusCode response)))
            (is (nil? (get-in (json/decode (.body response)) ["model" "method"])))
            (is (= 409 (.statusCode (request "POST" "/api/solve" "{}" revision))))
            (is (= template (current)))))
        (testing "draft settings are exported without mutating the server"
          (let [draft {:parameters {:resources [{:id "api" :servers 5}]}
                       :simulation {:timeUnit "minutes" :duration 80}}
                file (downloaded-model (request "POST" "/api/model.edn" (pr-str draft)))]
            (is (= (-> template
                       (assoc :time-unit :minutes :duration 80)
                       (assoc-in [:resources 0 :servers] 5))
                   file))
            (is (= template (current)))))
        (testing "layered tasks, calls, and run settings survive export"
          (let [path "examples/multitier-travel-search.edn"]
            (is (= 200 (.statusCode (request "PUT" "/api/model" (slurp path)))))
            (is (= (gui/read-model path) (current))))))
      (finally (stop)))))

(deftest parameter-edits-retain-demand-simulation-settings
  (let [path [:classes 0 :demands :cpu :simulation]
        original (assoc-in test-model [:classes 0 :demands :cpu]
                           {:service-time 0.1
                            :simulation {:service-time {:distribution :deterministic :value 0.2}}})
        edits (assoc-in (:parameters (gui/graph-data original))
                        [:classes 0 :demands 0 :serviceTime] 0.3)
        edited (gui/apply-parameters original edits)]
    (is (= 0.3 (get-in edited [:classes 0 :demands :cpu :service-time])))
    (is (= (get-in original path) (get-in edited path)))))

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

(deftest server-runs-and-retrieves-a-background-simulation
  (let [{:keys [url stop]} (gui/start! test-model {:port 0})
        client (HttpClient/newHttpClient)
        start-request (-> (HttpRequest/newBuilder (URI/create (str url "/api/simulations")))
                          (.header "Content-Type" "application/edn")
                          (.POST (HttpRequest$BodyPublishers/ofString
                                  "{:duration 0.5 :samplePeriod 0.1 :seed \"00000000000000000000000000000001\" :startTime \"2026-07-20T13:00:00Z\" :displayTimeZone \"America/Chicago\" :timeUnit \"seconds\"}"))
                          (.build))]
    (try
      (let [start-response (.send client start-request (HttpResponse$BodyHandlers/ofString))
            id (second (re-find #"\"id\":\"([^\"]+)\"" (.body start-response)))
            body (loop [attempt 0]
                   (let [request (-> (HttpRequest/newBuilder
                                      (URI/create (str url "/api/simulations/" id)))
                                     (.GET)
                                     (.build))
                         response (.send client request (HttpResponse$BodyHandlers/ofString))
                         body (.body response)]
                     (if (or (re-find #"\"status\":\"complete\"" body)
                             (= attempt 100))
                       body
                       (do (Thread/sleep 10) (recur (inc attempt))))))]
        (is (= 202 (.statusCode start-response)))
        (is (string? id))
        (is (re-find #"\"status\":\"complete\"" body))
        (is (re-find #"\"method\":\"discrete-event-simulation\"" body))
        (is (re-find #"\"startTime\":\"2026-07-20T13:00:00Z\"" body))
        (is (re-find #"\"displayTimeZone\":\"America/Chicago\"" body))
        (is (re-find #"\"series\":\[" body)))
      (finally (stop)))))

(deftest simulation-conflicts-and-failures-retain-the-last-completed-result
  (let [think-curve (fn [time]
                      (if (> time 0.2) -1.0 0.1))
        model (-> test-model
                  (assoc :duration 0.1 :sample-period 0.1)
                  (assoc-in [:classes 0 :simulation :think-time]
                            {:distribution :deterministic :value think-curve}))
        original-simulate simulation/simulate
        run-count (atom 0)
        first-run-release (CountDownLatch. 1)
        controlled-simulate
        (fn [simulation-model options]
          (case (swap! run-count inc)
            1 (do
                (when-not (.await first-run-release 5 TimeUnit/SECONDS)
                  (throw (ex-info "Timed out waiting to test a simulation conflict" {})))
                (original-simulate simulation-model options))
            2 (do
                (while (not ((:cancelled? options)))
                  (Thread/sleep 1))
                (original-simulate simulation-model options))
            (original-simulate simulation-model options)))]
    (with-redefs [simulation/simulate controlled-simulate]
      (let [{:keys [url stop]} (gui/start! model {:port 0})
            client (HttpClient/newHttpClient)
            post (fn [body]
                   (.send client
                          (-> (HttpRequest/newBuilder (URI/create (str url "/api/simulations")))
                              (.header "Content-Type" "application/edn")
                              (.POST (HttpRequest$BodyPublishers/ofString body))
                              (.build))
                          (HttpResponse$BodyHandlers/ofString)))
            poll (fn [id terminal]
                   (loop [attempt 0]
                     (let [response
                           (.send client
                                  (-> (HttpRequest/newBuilder
                                       (URI/create (str url "/api/simulations/" id)))
                                      (.GET)
                                      (.build))
                                  (HttpResponse$BodyHandlers/ofString))
                           body (.body response)]
                       (if (or (re-find terminal body) (= attempt 150))
                         body
                         (do (Thread/sleep 10) (recur (inc attempt)))))))]
        (try
          (let [first (post "{:duration 0.1 :samplePeriod 0.1 :seed \"00000000000000000000000000000001\"}")
                first-id (second (re-find #"\"id\":\"([^\"]+)\"" (.body first)))
                conflict (post "{:duration 0.1 :samplePeriod 0.1}")
                upload (model-request client url "PUT" "/api/model" (pr-str (gui/demo-model)))]
            (.countDown first-run-release)
            (let [completed (poll first-id #"\"status\":\"complete\"")
                  second-response (post "{:duration 2.0 :samplePeriod 0.1 :seed \"00000000000000000000000000000002\"}")
                  second-id (second (re-find #"\"id\":\"([^\"]+)\"" (.body second-response)))
                  cancel-response
                  (.send client
                         (-> (HttpRequest/newBuilder
                              (URI/create (str url "/api/simulations/" second-id)))
                             (.DELETE)
                             (.build))
                         (HttpResponse$BodyHandlers/ofString))
                  cancelled (poll second-id #"\"status\":\"cancelled\"")
                  third-response (post "{:duration 2.0 :samplePeriod 0.1 :seed \"00000000000000000000000000000003\"}")
                  third-id (second (re-find #"\"id\":\"([^\"]+)\"" (.body third-response)))
                  failed (poll third-id #"\"status\":\"failed\"")]
              (is (= 202 (.statusCode first)))
              (is (= 409 (.statusCode conflict)))
              (is (= 409 (.statusCode upload)))
              (is (re-find #"\"status\":\"complete\"" completed))
              (is (= 202 (.statusCode second-response)))
              (is (= 202 (.statusCode cancel-response)))
              (is (re-find #"\"status\":\"cancelled\"" cancelled))
              (is (re-find #"00000000000000000000000000000001" cancelled))
              (is (= 202 (.statusCode third-response)))
              (is (re-find #"\"status\":\"failed\"" failed))
              (is (re-find #"\"result\":\{" failed))
              (is (re-find #"00000000000000000000000000000001" failed))))
          (finally (stop)))))))
