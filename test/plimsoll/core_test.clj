(ns plimsoll.core-test
  (:require [plimsoll.core :as pdq]
            [clojure.test :refer [deftest is testing]]))

(defn approx=
  ([expected actual] (approx= expected actual 1.0e-6))
  ([expected actual tolerance]
   (<= (abs (- expected actual)) tolerance)))

(deftest open-single-node-mm1
  (let [m (pdq/model
           :mm1
           [(pdq/resource :cpu)]
           [(pdq/open-class :web 2.0 {:cpu 0.1})])
        s (pdq/solve m)]
    (is (:stable? s))
    (is (approx= 2.0 (get-in s [:classes :web :throughput])))
    (is (approx= 0.125 (get-in s [:classes :web :response-time])))
    (is (approx= 0.25 (get-in s [:classes :web :queue-length])))
    (is (approx= 0.2 (get-in s [:nodes :cpu :utilization])))))

(deftest open-multiple-resources-with-visits
  (let [m (pdq/model
           :web-app
           [(pdq/resource :cpu)
            (pdq/resource :disk)]
           [(pdq/open-class :web 4.0 {:cpu {:visits 2 :service-time 0.02}
                                      :disk {:visits 1 :service-time 0.04}})])
        s (pdq/solve m)]
    (is (:stable? s))
    (is (approx= 0.16 (get-in s [:nodes :cpu :utilization])))
    (is (approx= 0.16 (get-in s [:nodes :disk :utilization])))
    (is (pos? (get-in s [:classes :web :response-time])))))

(deftest saturated-open-node-is-reported
  (let [m (pdq/model
           :overloaded
           [(pdq/resource :cpu)]
           [(pdq/open-class :web 12.0 {:cpu 0.1})])
        s (pdq/solve m)]
    (is (false? (:stable? s)))
    (is (= Double/POSITIVE_INFINITY
           (get-in s [:classes :web :response-time])))))

(deftest closed-interactive-single-server
  (let [m (pdq/model
           :terminal-system
           [(pdq/resource :cpu)]
           [(pdq/closed-class :users 3 10.0 {:cpu 1.0})])
        s (pdq/solve m)]
    (is (:stable? s))
    (is (approx= 0.26794 (get-in s [:classes :users :throughput]) 1.0e-4))
    (is (approx= 1.19672 (get-in s [:classes :users :response-time]) 1.0e-4))
    (is (approx= 0.32064 (get-in s [:nodes :cpu :queue-length]) 1.0e-4))))

(deftest closed-multiclass-mva
  (let [m (pdq/model
           :multiclass-terminal-system
           [(pdq/resource :cpu)
            (pdq/resource :disk)]
           [(pdq/closed-class :interactive 2 8.0 {:cpu 0.06 :disk 0.04})
            (pdq/closed-class :batch 1 0.0 {:cpu 0.10 :disk 0.12})])
        s (pdq/solve m)]
    (is (:stable? s))
    (is (= :closed-multiclass-mva (:method s)))
    (is (pos? (get-in s [:classes :interactive :throughput])))
    (is (pos? (get-in s [:classes :batch :throughput])))
    (is (pos? (get-in s [:nodes :cpu :classes :interactive :queue-length])))
    (is (pos? (get-in s [:nodes :disk :classes :batch :queue-length])))))

(deftest mixed-open-closed-model
  (let [m (pdq/model
           :mixed-system
           [(pdq/resource :cpu)
            (pdq/resource :think {:kind :delay})]
           [(pdq/open-class :api 2.0 {:cpu 0.05})
            (pdq/closed-class :users 3 2.0 {:cpu 0.10 :think 0.5})])
        s (pdq/solve m)]
    (is (:stable? s))
    (is (:approximate? s))
    (is (= :mixed-open-closed-mva-approx (:method s)))
    (is (approx= 2.0 (get-in s [:classes :api :throughput])))
    (is (pos? (get-in s [:classes :users :throughput])))
    (is (contains? (get-in s [:nodes :cpu :classes]) :api))
    (is (contains? (get-in s [:nodes :cpu :classes]) :users))))

(deftest pdq-flavored-aliases
  (let [m (pdq/init-model
           :alias-model
           [(pdq/create-node :cpu)]
           [(pdq/create-open :web 1.0 {:cpu 0.01})])
        s (pdq/solve m)]
    (is (:stable? s))
    (is (approx= 0.01 (get-in s [:nodes :cpu :utilization])))))

(deftest pdq-flavored-pure-builder-and-getters
  (let [m (-> (pdq/init-model :builder-model)
              (pdq/add-resource (pdq/create-multi-node 3 :server))
              (pdq/add-class (pdq/create-open :work 2.0 {}))
              (pdq/set-demand :server :work 1.0))
        s (pdq/solve m)]
    (is (= 2 (:plimsoll/schema-version m)))
    (is (= [:server] (get-in m [:classes 0 :route])))
    (is (:stable? s))
    (is (= 1 (pdq/get-nodes-count s)))
    (is (= 1 (pdq/get-streams-count s)))
    (is (approx= 2.0 (pdq/get-thruput s :work)))
    (is (approx= 1.44444 (pdq/get-response s :work) 1.0e-5))
    (is (approx= 2.0 (pdq/get-utilization s :server)))
    (is (approx= 2.88889 (pdq/get-queue-length s :server) 1.0e-5))
    (is (approx= 1.44444 (pdq/get-residence-time s :server :work) 1.0e-5))))

(deftest closed-single-msc-fesc
  (let [m (pdq/model
           :cloud
           [(pdq/create-multiserver-closed 300 :Threads)]
           [(pdq/closed-class :Requests 490 0.0 {:Threads 0.444})])
        s (pdq/solve m)]
    (is (= :closed-single-msc-fesc (:method s)))
    (is (false? (:approximate? s)))
    (is (approx= 675.6756756756756
                 (get-in s [:classes :Requests :throughput])))
    (is (approx= 0.7252
                 (get-in s [:classes :Requests :response-time])))
    (is (approx= 300.0
                 (get-in s [:nodes :Threads :utilization])))
    (is (approx= 1.0
                 (get-in s [:nodes :Threads :utilization-per-server])))))

(deftest msc-scope-is-explicit
  (let [m (pdq/model
           :unsupported-msc
           [(pdq/create-multiserver-closed 2 :Threads)
            (pdq/resource :cpu)]
           [(pdq/closed-class :Requests 3 0.0 {:Threads 0.5 :cpu 0.1})])]
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"Exact MSC support currently matches PDQ 7 FESC scope"
         (pdq/solve m)))))

(deftest closed-model-bounds
  (let [m (pdq/model
           :bounds
           [(pdq/resource :cpu)
            (pdq/resource :disk)]
           [(pdq/closed-class :users 10 5.0 {:cpu 0.2 :disk 0.1})])
        bounds (pdq/closed-bounds m)]
    (is (= :cpu (get-in bounds [:users :bottleneck])))
    (is (approx= 0.3 (get-in bounds [:users :minimum-response-time])))
    (is (pos? (get-in bounds [:users :throughput-upper-bound])))))

(deftest text-report-is-usable
  (let [s (pdq/solve
           (pdq/model :mm1 [(pdq/resource :cpu)]
                      [(pdq/open-class :web 2.0 {:cpu 0.1})]))
        r (pdq/report s)]
    (is (re-find #"Model: :mm1" r))
    (is (re-find #"Class" r))
    (is (re-find #"cpu" r))))
