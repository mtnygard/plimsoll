(ns plimsoll.dynatrace
  "Bounded, read-only Dynatrace Grail/Smartscape DQL import."
  (:require [plimsoll.connector-http :as http]
            [plimsoll.json :as json]
            [plimsoll.study :as study]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io PushbackReader]
           [java.time Instant]))

(def schema-version 1)

(def ^:private default-scopes
  ["storage:buckets:read" "storage:spans:read" "storage:metrics:read"
   "storage:entities:read" "storage:smartscape:read"])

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
      (when (or (= value ::eof) (not= trailing ::eof))
        (throw (ex-info "Dynatrace profile must contain one EDN map"
                        {:code :invalid-dynatrace-profile})))
      (when-not (= schema-version (:plimsoll.dynatrace/schema-version value))
        (throw (ex-info "Dynatrace profile schema version must be 1"
                        {:code :invalid-dynatrace-profile})))
      (when-not (seq (:queries value))
        (throw (ex-info "Dynatrace profile requires :queries"
                        {:code :invalid-dynatrace-profile})))
      (when (contains-credential? value)
        (throw (ex-info "Dynatrace profiles must not contain credentials"
                        {:code :credential-in-profile})))
      value)))

(defn- environment! [name]
  (or (*getenv* name)
      (throw (ex-info (str name " is required")
                      {:code :missing-connector-credential :variable name}))))

(defn- token! [client-id client-secret sso-url scopes]
  (let [body (http/query-string
              {:grant_type "client_credentials"
               :client_id client-id
               :client_secret client-secret
               :scope (str/join " " scopes)})
        response
        (-> (http/request!
             {:method :post
              :url sso-url
              :headers {"Content-Type" "application/x-www-form-urlencoded"}
              :body body})
            (http/successful! "Dynatrace OAuth"))
        decoded (json/decode (:body response))]
    (or (get decoded "access_token")
        (throw (ex-info "Dynatrace OAuth response omitted access_token"
                        {:code :invalid-auth-response})))))

(defn- query-text [template from to]
  (-> (str template)
      (str/replace "${from}" (str from))
      (str/replace "${to}" (str to))))

(defn- query! [endpoint token dql from to]
  (let [execute-url (str (str/replace endpoint #"/$" "")
                         "/platform/storage/query/v1/query:execute")
        headers {"Authorization" (str "Bearer " token)
                 "Content-Type" "application/json"}
        initial
        (-> (http/request!
             {:method :post :url execute-url :headers headers
              :body (json/encode {:query dql
                                  :startTimestamp (str from)
                                  :endTimestamp (str to)
                                  :requestTimeoutMilliseconds 30000})})
            (http/successful! "Dynatrace DQL execution")
            :body
            json/decode)]
    (loop [result initial attempt 0]
      (if (or (contains? result "result")
              (= "SUCCEEDED" (get result "state")))
        result
        (if-let [request-token (get result "requestToken")]
        (do
          (when (>= attempt 60)
            (throw (ex-info "Dynatrace DQL query did not complete"
                            {:code :connector-timeout})))
          (Thread/sleep (min 2000 (+ 250 (* attempt 100))))
          (let [poll-url (str (str/replace endpoint #"/$" "")
                              "/platform/storage/query/v1/query:poll?"
                              (http/query-string {:request-token request-token}))
                polled (-> (http/request! {:method :get :url poll-url
                                           :headers headers})
                           (http/successful! "Dynatrace DQL polling")
                           :body json/decode)]
            (recur polled (inc attempt))))
        (throw (ex-info "Dynatrace DQL response contained neither result nor requestToken"
                        {:code :invalid-connector-response})))))))

(defn- path-value [value path]
  (reduce (fn [current part]
            (when current
              (get current (if (keyword? part) (name part) (str part)))))
          value path))

(defn- records [result query]
  (or (path-value result (or (:records-path query) ["result" "records"]))
      (path-value result ["records"])
      []))

(defn- field [record query key]
  (let [path (get-in query [:fields key])]
    (when path
      (path-value record (if (sequential? path) path (str/split (str path) #"\."))))))

(defn- normalized-artifacts [query-results window imports]
  (let [resource-records
        (for [[query result] query-results
              :when (= :resources (:role query))
              record (records result query)]
          {:id (str (field record query :id))
           :candidate-type :service
           :included nil
           :kind nil
           :servers (some-> (field record query :servers) long)})
        topology
        (for [[query result] query-results
              :when (= :topology (:role query))
              record (records result query)
              :let [source (field record query :source)
                    target (field record query :target)]
              :when (and source target)]
          {:source (str source) :target (str target)
           :observations (long (or (field record query :count) 1))})
        workload-records
        (for [[query result] query-results
              :when (= :workloads (:role query))
              record (records result query)
              :let [id (field record query :id)
                    entry (field record query :entry)]
              :when (and id entry)]
          {:id (str id) :operation (str id) :entry (str entry)
           :type :open :included nil
           :arrival-rate (some-> (field record query :arrival-rate) double)
           :route (vec (or (field record query :route) [(str entry)]))
           :demands {}})
        demand-records
        (for [[query result] query-results
              :when (= :demands (:role query))
              record (records result query)
              :let [class-id (field record query :class)
                    resource-id (field record query :resource)]
              :when (and class-id resource-id)]
          {:class (str class-id) :resource (str resource-id)
           :visits (some-> (field record query :visits) double)
           :service-time (some-> (field record query :service-time) double)})
        workloads
        (mapv
         (fn [workload]
           (assoc workload :demands
                  (into {}
                        (for [demand demand-records
                              :when (= (:id workload) (:class demand))]
                          [(:resource demand)
                           (select-keys demand [:visits :service-time])]))))
         workload-records)
        resources (vec (vals (into {} (map (juxt :id identity) resource-records))))
        unresolved
        (vec
         (concat
          (mapcat (fn [resource]
                    (concat
                     [{:entity :resource :id (:id resource) :field :included}
                      {:entity :resource :id (:id resource) :field :kind}]
                     (when-not (:servers resource)
                       [{:entity :resource :id (:id resource) :field :servers}])))
                  resources)
          (mapcat
           (fn [workload]
             (concat
              [{:entity :workload :id (:id workload) :field :included}
               {:entity :workload :id (:id workload) :field :type}
               {:entity :workload :id (:id workload) :field :route}]
              (when-not (:arrival-rate workload)
                [{:entity :workload :id (:id workload)
                  :field :arrival-rate}])
              (mapcat
               (fn [[resource demand]]
                 (concat
                  [{:entity :workload :id (:id workload)
                    :field :visits :resource resource}]
                  (when-not (:service-time demand)
                    [{:entity :workload :id (:id workload)
                      :field :service-time :resource resource}])))
               (:demands workload))))
           workloads)))
        observations
        (vec
         (concat
          (for [resource resources]
            {:target {:entity :resource :id (:id resource) :field :identity}
             :state :measured :value (:id resource) :unit :identity
             :source imports :method :dynatrace-smartscape})
          (for [workload workloads]
            {:target {:entity :workload :id (:id workload) :field :arrival-rate}
             :state (if (:arrival-rate workload) :derived :missing)
             :value (:arrival-rate workload) :unit :per-second
             :source imports :method :dynatrace-dql})))]
    {:evidence {:plimsoll.evidence/schema-version 1 :window window
                :observations observations :diagnostics []}
     :discovery {:plimsoll.discovery/schema-version 1 :window window
                 :resources resources :workloads workloads
                 :topology (vec topology) :unresolved unresolved
                 :diagnostics []}}))

(defn import! [root profile-file from to]
  (let [_ (Instant/parse from)
        _ (Instant/parse to)
        profile (read-profile profile-file)
        endpoint (environment! "PLIMSOLL_DYNATRACE_URL")
        client-id (environment! "PLIMSOLL_DYNATRACE_CLIENT_ID")
        client-secret (environment! "PLIMSOLL_DYNATRACE_CLIENT_SECRET")
        sso-url (or (*getenv* "PLIMSOLL_DYNATRACE_SSO_URL")
                    "https://sso.dynatrace.com/sso/oauth2/token")
        token (token! client-id client-secret sso-url
                      (or (:scopes profile) default-scopes))
        mapping-import (study/preserve-import!
                        root profile-file :dynatrace-profile
                        {:schema-version schema-version})
        query-results
        (vec
         (for [query (:queries profile)
               :let [dql (query-text (:dql query) from to)
                     result (query! endpoint token dql from to)]]
           [(assoc query :executed-dql dql) result]))
        result-imports
        (mapv
         (fn [[query result]]
           (study/preserve-import-bytes!
            root (json/encode result) ".json" :dynatrace-query-result
            {:role (:role query) :query (:executed-dql query)
             :window {:start from :end to}}))
         query-results)
        import-ids (into [(:id mapping-import)] (map :id result-imports))
        normalized (normalized-artifacts query-results
                                         {:start from :end to}
                                         import-ids)
        evidence (study/save-edn-artifact! root :evidence
                                           (:evidence normalized) import-ids)
        discovery (study/save-edn-artifact! root :discovery
                                            (:discovery normalized)
                                            [(:id evidence)])]
    {:schemaVersion schema-version :valid true
     :source "dynatrace" :imports import-ids
     :evidence (:id evidence) :discovery (:id discovery)
     :resources (count (get-in normalized [:discovery :resources]))
     :workloads (count (get-in normalized [:discovery :workloads]))
     :unresolved (count (get-in normalized [:discovery :unresolved]))}))
