(ns plimsoll.dynatrace-notebook-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [plimsoll.json :as json])
  (:import [java.util UUID]))

(def notebook-resource "dynatrace/model-extraction-notebook.json")

(defn- notebook []
  (some-> notebook-resource io/resource slurp json/decode))

(defn- valid-uuid? [value]
  (try
    (UUID/fromString value)
    true
    (catch IllegalArgumentException _
      false)))

(deftest dynatrace-notebook-is-a-generic-schema-v7-example
  (let [document (notebook)
        sections (get document "sections")
        ids (map #(get % "id") sections)
        dql-sections (filter #(= "dql" (get % "type")) sections)
        markdown-sections (filter #(= "markdown" (get % "type")) sections)]
    (testing "document structure"
      (is (some? document))
      (is (= "7" (get document "version")))
      (is (= {"from" "now()-2h" "to" "now()"}
             (get document "defaultTimeframe")))
      (is (= [] (get document "defaultSegments")))
      (is (seq dql-sections))
      (is (seq markdown-sections))
      (is (= (count ids) (count (distinct ids))))
      (is (every? valid-uuid? ids)))
    (testing "queries inherit notebook scope and use bounded unsampled reads"
      (doseq [section dql-sections
              :let [state (get section "state")
                    input (get state "input")
                    query-settings (get state "querySettings")]]
        (is (seq (get input "value")))
        (is (not (contains? input "timeframe")))
        (is (not (contains? section "filterSegments")))
        (is (not (contains? section "drilldownPath")))
        (is (not (contains? section "previousFilterSegments")))
        (is (= 10 (get query-settings "defaultScanLimitGbytes")))
        (is (false? (get query-settings "enableSampling")))
        (is (map? (get state "visualizationSettings")))))
    (testing "the example contains no tenant credentials or fixed tenant scope"
      (let [serialized (pr-str document)
            introduction (get (first sections) "markdown")]
        (is (.startsWith introduction "# Plimsoll model extraction\n"))
        (is (.contains introduction
                       "https://github.com/mtnygard/plimsoll"))
        (is (.contains introduction
                       "built-in Dynatrace extractor is the preferred approach"))
        (is (.contains introduction
                       "does not have the API-level authorization"))
        (is (not (.contains introduction
                            "first contact with Plimsoll")))
        (is (not (re-find #"(?i)api-token|client-secret|access-token"
                          serialized)))
        (is (not (re-find #"(?i)\\.live\\.dynatrace\\.com"
                          serialized)))))))
