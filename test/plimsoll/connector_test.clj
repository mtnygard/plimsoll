(ns plimsoll.connector-test
  (:require [plimsoll.connector-http :as http]
            [plimsoll.discovery :as discovery]
            [plimsoll.dynatrace :as dynatrace]
            [plimsoll.prometheus :as prometheus]
            [plimsoll.study :as study]
            [plimsoll.study-test :refer [with-temp-study]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- ok [body] {:status 200 :headers {} :body body})

(deftest dynatrace-import-is-read-only-and-does-not-persist-credentials
  (with-temp-study
    (fn [root]
      (study/init-study! root "dynatrace" nil)
      (let [profile (io/file root "dynatrace.edn")]
        (spit profile
              (pr-str
               {:plimsoll.dynatrace/schema-version 1
                :queries
                [{:role :resources :dql "resources"
                  :fields {:id "id" :servers "servers"}}
                 {:role :topology :dql "topology"
                  :fields {:source "source" :target "target" :count "count"}}
                 {:role :workloads :dql "workloads"
                  :fields {:id "id" :entry "entry"
                           :arrival-rate "arrival" :route "route"}}
                 {:role :demands :dql "demands"
                  :fields {:class "class" :resource "resource"
                           :visits "visits" :service-time "serviceTime"}}]}))
        (binding
            [dynatrace/*getenv*
             (fn [name]
               (get {"PLIMSOLL_DYNATRACE_URL" "https://tenant.example"
                     "PLIMSOLL_DYNATRACE_CLIENT_ID" "client"
                     "PLIMSOLL_DYNATRACE_CLIENT_SECRET" "top-secret"}
                    name))
             http/*send*
             (fn [request]
               (cond
                 (str/includes? (:url request) "oauth2/token")
                 (ok "{\"access_token\":\"ephemeral-token\"}")

                 (str/includes? (:body request) "resources")
                 (ok "{\"result\":{\"records\":[{\"id\":\"api\",\"servers\":2},{\"id\":\"db\",\"servers\":1}]}}")

                 (str/includes? (:body request) "topology")
                 (ok "{\"result\":{\"records\":[{\"source\":\"api\",\"target\":\"db\",\"count\":20}]}}")

                 (str/includes? (:body request) "workloads")
                 (ok "{\"result\":{\"records\":[{\"id\":\"web\",\"entry\":\"api\",\"arrival\":2.0,\"route\":[\"api\",\"db\"]}]}}")

                 :else
                 (ok "{\"result\":{\"records\":[{\"class\":\"web\",\"resource\":\"api\",\"visits\":1.0,\"serviceTime\":0.1},{\"class\":\"web\",\"resource\":\"db\",\"visits\":1.0,\"serviceTime\":0.2}]}}")))]
          (let [result (dynatrace/import!
                        root profile
                        "2026-01-01T00:00:00Z"
                        "2026-01-01T00:10:00Z")
                manifest-text (pr-str (study/read-manifest root))
                discovery-data (discovery/current-discovery root)]
            (is (= 2 (:resources result)))
            (is (= 1 (:workloads result)))
            (is (= 0.2 (get-in discovery-data
                               [:workloads 0 :demands "db" :service-time])))
            (is (not (str/includes? manifest-text "top-secret")))
            (is (not (str/includes? manifest-text "ephemeral-token")))))))))

(deftest prometheus-enriches-an-existing-topology-without-inventing-routes
  (with-temp-study
    (fn [root]
      (study/init-study! root "prometheus" nil)
      (let [base {:plimsoll.discovery/schema-version 1
                  :window {:start "2026-01-01T00:00:00Z"
                           :end "2026-01-01T00:10:00Z"}
                  :resources [{:id "api" :included nil :kind nil :servers 1}]
                  :workloads [{:id "web" :type :open :included nil
                               :entry "api" :arrival-rate nil
                               :route ["api"]
                               :demands {"api" {:visits 1.0
                                                :service-time 0.1}}}]
                  :topology [] :unresolved [] :diagnostics []}
            _ (study/save-edn-artifact! root :discovery base [])
            profile (io/file root "prometheus.edn")]
        (spit profile
              (pr-str
               {:plimsoll.prometheus/schema-version 1
                :queries [{:role :arrival-rate
                           :promql "sum(rate(http_requests_total[5m]))"
                           :labels {:class :class}
                           :aggregation :average
                           :unit :per-second}]}))
        (binding [prometheus/*getenv*
                  (fn [name]
                    (get {"PLIMSOLL_PROMETHEUS_URL"
                          "https://prometheus.example"} name))
                  http/*send*
                  (fn [_]
                    (ok "{\"status\":\"success\",\"data\":{\"result\":[{\"metric\":{\"class\":\"web\"},\"values\":[[1,\"2.0\"],[2,\"2.0\"]]}]}}"))]
          (let [result (prometheus/import!
                        root profile
                        "2026-01-01T00:00:00Z"
                        "2026-01-01T00:10:00Z")
                updated (discovery/current-discovery root)]
            (is (= 1 (:observationCount result)))
            (is (= 2.0 (get-in updated [:workloads 0 :arrival-rate])))
            (is (= ["api"] (get-in updated [:workloads 0 :route])))))))))
