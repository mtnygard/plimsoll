(ns plimsoll.acceptance-runner
  (:require [plimsoll.acceptance :as acceptance]
            [clojure.java.io :as io]))

(defn- print-failure
  [example-id failure]
  (println "FAIL" example-id (:path failure)
           "expected=" (:expected failure)
           "actual=" (:actual failure)
           "reason=" (:reason failure)))

(defn -main
  [& [catalog-path]]
  (let [path (or catalog-path "test/fixtures/pdq_catalog.edn")
        file (io/file path)]
    (when-not (.exists file)
      (binding [*out* *err*]
        (println "Missing PDQ catalog fixture:" path))
      (System/exit 2))
    (let [summary (acceptance/compare-catalog (acceptance/read-catalog file))]
      (println "PDQ catalog:" (:catalog summary))
      (println "Examples:" (:example-count summary))
      (println "Checks:" (:check-count summary))
      (println "Failures:" (:failure-count summary))
      (doseq [result (:results summary)
              failure (:failures result)]
        (print-failure (:id result) failure))
      (when-not (:passed? summary)
        (System/exit 1)))))
