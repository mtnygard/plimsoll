(ns plimsoll.agent-test
  (:require [plimsoll.agent :as agent]
            [plimsoll.otel :as otel]
            [plimsoll.study :as study]
            [plimsoll.study-test :refer [with-temp-study]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest agent-exchange-is-redacted-validated-and-non-mutating
  (with-temp-study
    (fn [root]
      (study/init-study! root "agent-review" nil)
      (otel/import! root
                    "test/fixtures/otel/traces.jsonl"
                    "test/fixtures/otel/metrics.jsonl"
                    "test/fixtures/otel/mapping.edn")
      (let [request-file (io/file root "request-export.edn")
            exported (agent/export-request! root request-file)
            request-text (slurp request-file)
            proposal-file (io/file root "proposals.edn")]
        (is (false? (:rawTelemetryIncluded exported)))
        (is (not (str/includes? request-text "\"traceId\"")))
        (is (str/includes? request-text ":no-raw-telemetry-included true"))
        (spit proposal-file
              (pr-str
               {:plimsoll.agent/proposal-schema-version 1
                :provider "test"
                :model "fixture"
                :proposals
                [{:target {:entity :resource :id "checkout-api"
                           :field :kind}
                  :value :queue
                  :rationale "Finite service capacity"
                  :limitations "Worker implementation not observed"
                  :likely-impact "Controls queueing at the API"
                  :evidence-refs ["evidence-001"]}]}))
        (let [imported (agent/import-proposals! root proposal-file)]
          (is (= 1 (:proposalCount imported)))
          (is (nil? (study/active-artifact root :assumptions)))
          (is (= :agent-proposals
                 (:type (study/active-artifact root :agent-proposals)))))
        (spit proposal-file
              (pr-str
               {:plimsoll.agent/proposal-schema-version 1
                :proposals
                [{:target {:entity :resource :id "checkout-api"
                           :field :identity}
                  :value "something-else"
                  :rationale "Not allowed"
                  :limitations "None"
                  :likely-impact "Would replace evidence"
                  :evidence-refs ["evidence-001"]}]}))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"failed validation"
                              (agent/import-proposals! root proposal-file)))))))
