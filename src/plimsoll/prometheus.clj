(ns plimsoll.prometheus
  "Bounded Prometheus query_range evidence adapter."
  (:require [plimsoll.connector-http :as http]
            [plimsoll.json :as json]
            [plimsoll.study :as study]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io PushbackReader]
           [java.time Instant]))

(def schema-version 1)
(def ^:dynamic *getenv* #(System/getenv %))

(defn- credential-key? [key]
  (boolean (re-find #"(?i)(secret|password|token|api[-_]?key|client[-_]?id)"
                    (name key))))

(defn- contains-credential? [value]
  (cond
    (map? value) (or (some credential-key? (keys value))
                     (some contains-credential? (vals value)))
    (sequential? value) (some contains-credential? value)
    :else false))

(defn- read-profile [path]
  (with-open [reader (PushbackReader. (io/reader path))]
    (let [value (edn/read {:eof ::eof} reader)
          trailing (edn/read {:eof ::eof} reader)]
      (when (or (= value ::eof) (not= trailing ::eof)
                (not= schema-version
                      (:plimsoll.prometheus/schema-version value))
                (not (seq (:queries value))))
        (throw (ex-info "Prometheus profile schema version 1 requires :queries"
                        {:code :invalid-prometheus-profile})))
      (when (contains-credential? value)
        (throw (ex-info "Prometheus profiles must not contain credentials"
                        {:code :credential-in-profile})))
      value)))

(defn- samples [response]
  (for [series (get-in response ["data" "result"] [])
        :let [labels (get series "metric" {})
              values (or (get series "values")
                         (when-let [value (get series "value")] [value]))]]
    {:labels labels
     :values (vec
              (keep (fn [[timestamp value]]
                      (try [(double timestamp) (Double/parseDouble (str value))]
                           (catch Exception _ nil)))
                    values))}))

(defn- aggregate [values mode]
  (when (seq values)
    (case mode
      :sum (reduce + values)
      :last (last values)
      :constant (when (= 1 (count (distinct values))) (first values))
      (/ (reduce + values) (count values)))))

(defn- query! [endpoint token query from to step]
  (let [url (str (str/replace endpoint #"/$" "")
                 "/api/v1/query_range?"
                 (http/query-string {:query (:promql query)
                                     :start from :end to :step step}))
        response (-> (http/request!
                      {:method :get :url url
                       :headers (cond-> {}
                                  token (assoc "Authorization"
                                               (str "Bearer " token)))})
                     (http/successful! "Prometheus query_range"))
        decoded (json/decode (:body response))]
    (when-not (= "success" (get decoded "status"))
      (throw (ex-info "Prometheus query returned a non-success status"
                      {:code :invalid-connector-response})))
    decoded))

(defn- evidence-observations [query response import-id]
  (let [class-label (some-> query :labels :class name)
        resource-label (some-> query :labels :resource name)
        scale (double (or (:scale query) 1.0))]
    (vec
     (for [series (samples response)
           :let [id (case (:role query)
                      :arrival-rate (get-in series [:labels class-label])
                      (get-in series [:labels resource-label]))
                 value (some-> (aggregate (map second (:values series))
                                         (or (:aggregation query) :average))
                               (* scale))]
           :when (and id (number? value))]
       {:target
        (case (:role query)
          :arrival-rate {:entity :workload :id (str id) :field :arrival-rate}
          :capacity {:entity :resource :id (str id) :field :servers}
          :utilization {:entity :resource :id (str id) :field :utilization}
          :service-demand
          {:entity :workload
           :id (str (get-in series [:labels class-label]))
           :resource (str (get-in series [:labels resource-label]))
           :field :service-demand}
          {:entity :metric :id (str id) :field (:role query)})
        :state :derived :value value
        :unit (or (:unit query) :unknown)
        :source [import-id]
        :method :prometheus-query-range
        :selector (:promql query)}))))

(defn- apply-observation [discovery observation]
  (let [{:keys [entity id field resource]} (:target observation)
        value (:value observation)]
    (case entity
      :resource
      (update discovery :resources
              (fn [resources]
                (mapv (fn [candidate]
                        (if (= id (:id candidate))
                          (case field
                            :servers (assoc candidate :servers
                                            (when (pos-int? (long value))
                                              (long value)))
                            :utilization (assoc-in candidate
                                                  [:observed :utilization]
                                                  value)
                            candidate)
                          candidate))
                      resources)))
      :workload
      (update discovery :workloads
              (fn [workloads]
                (mapv (fn [candidate]
                        (if (= id (:id candidate))
                          (case field
                            :arrival-rate (assoc candidate :arrival-rate value)
                            :service-demand
                            (let [visits (get-in candidate
                                                 [:demands resource :visits])]
                              (if (and visits (pos? visits))
                                (assoc-in candidate
                                          [:demands resource :service-time]
                                          (/ value visits))
                                candidate))
                            candidate)
                          candidate))
                      workloads)))
      discovery)))

(defn import! [root profile-file from to]
  (let [_ (Instant/parse from)
        _ (Instant/parse to)
        profile (read-profile profile-file)
        endpoint (or (*getenv* "PLIMSOLL_PROMETHEUS_URL")
                     (throw (ex-info "PLIMSOLL_PROMETHEUS_URL is required"
                                     {:code :missing-connector-credential})))
        token (*getenv* "PLIMSOLL_PROMETHEUS_TOKEN")
        discovery-descriptor (study/active-artifact root :discovery)]
    (when-not discovery-descriptor
      (throw (ex-info "Prometheus import requires an existing discovery topology"
                      {:code :discovery-not-found})))
    (let [mapping-import (study/preserve-import!
                          root profile-file :prometheus-profile
                          {:schema-version schema-version})
          query-results
          (vec
           (for [query (:queries profile)
                 :let [response (query! endpoint token query from to
                                        (or (:step query) "60s"))
                       import (study/preserve-import-bytes!
                               root (json/encode response) ".json"
                               :prometheus-query-result
                               {:role (:role query) :query (:promql query)
                                :window {:start from :end to}})]]
             {:query query :response response :import import}))
          observations
          (vec
           (mapcat #(evidence-observations (:query %) (:response %)
                                          (get-in % [:import :id]))
                   query-results))
          import-ids (into [(:id mapping-import)]
                           (map #(get-in % [:import :id]) query-results))
          previous-evidence-descriptor (study/active-artifact root :evidence)
          previous-evidence (when previous-evidence-descriptor
                              (study/read-artifact
                               root previous-evidence-descriptor))
          evidence-data {:plimsoll.evidence/schema-version 1
                         :window {:start from :end to}
                         :observations
                         (vec (concat (:observations previous-evidence)
                                      observations))
                         :diagnostics
                         (vec (:diagnostics previous-evidence))}
          evidence (study/save-edn-artifact! root :evidence
                                             evidence-data
                                             (cond-> import-ids
                                               previous-evidence-descriptor
                                               (conj
                                                (:id
                                                 previous-evidence-descriptor))))
          previous (study/read-artifact root discovery-descriptor)
          updated (reduce apply-observation previous observations)
          updated (assoc updated :window {:start from :end to})
          discovery (study/save-edn-artifact!
                     root :discovery updated
                     [(:id discovery-descriptor) (:id evidence)])]
      {:schemaVersion schema-version :valid true :source "prometheus"
       :imports import-ids :evidence (:id evidence)
       :discovery (:id discovery)
       :observationCount (count observations)})))
