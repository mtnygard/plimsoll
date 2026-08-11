(ns plimsoll.performance-runner
  "Controlled benchmark harness for simulation performance guardrails."
  (:gen-class)
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [plimsoll.simulation :as simulation]))

(def default-models
  ["test/fixtures/performance/layered-forwarding.edn"
   "test/fixtures/performance/layered-depth-10.edn"])

(def minimum-events-per-second 500000.0)
(def maximum-regression 0.10)

(defn- parse-options [args]
  (loop [remaining (seq args) options {:models []}]
    (if-let [arg (first remaining)]
      (case arg
        "--enforce" (recur (next remaining) (assoc options :enforce? true))
        "--report" (recur (nnext remaining) (assoc options :report-path (second remaining)))
        "--compare" (recur (nnext remaining) (assoc options :compare-path (second remaining)))
        (recur (next remaining) (update options :models conj arg)))
      options)))

(defn- median [values]
  (let [ordered (vec (sort values))]
    (nth ordered (quot (count ordered) 2))))

(defn benchmark-model
  "Warm once, then return median kernel throughput across three complete runs."
  [path]
  (let [model-value (-> path io/reader java.io.PushbackReader. edn/read)
        _ (simulation/simulate model-value)
        samples
        (vec
         (for [_ (range 3)]
           (let [started (System/nanoTime)
                 result (simulation/simulate model-value)
                 elapsed (/ (- (System/nanoTime) started) 1.0e9)
                 events (:events-processed result)]
             {:seconds elapsed
              :events events
              :events-per-second (/ events elapsed)
              :engine-work (:engine-work result)})))
        throughput (median (map :events-per-second samples))]
    {:model path
     :events-per-second throughput
     :passes-floor (>= throughput minimum-events-per-second)
     :samples samples}))

(defn- regression-comparison [results baseline]
  (let [by-model (into {} (map (juxt :model identity) (:results baseline)))]
    (mapv (fn [candidate]
            (let [previous (get by-model (:model candidate))
                  ratio (when previous
                          (/ (:events-per-second candidate)
                             (:events-per-second previous)))
                  regression (when ratio (- 1.0 ratio))]
              {:model (:model candidate)
               :baseline-events-per-second (:events-per-second previous)
               :candidate-events-per-second (:events-per-second candidate)
               :regression regression
               :passes-regression (and previous (<= regression maximum-regression))}))
          results)))

(defn -main [& args]
  (let [{:keys [enforce? report-path compare-path models]} (parse-options args)
        paths (if (seq models) models default-models)
        results (mapv benchmark-model paths)
        baseline (when compare-path
                   (with-open [reader (java.io.PushbackReader. (io/reader compare-path))]
                     (edn/read reader)))
        comparisons (when baseline (regression-comparison results baseline))
        floor-passed (every? :passes-floor results)
        regression-passed (or (nil? comparisons) (every? :passes-regression comparisons))
        passed (and floor-passed regression-passed)
        report {:guardrail-events-per-second minimum-events-per-second
                :maximum-regression maximum-regression
                :passed passed
                :results results
                :comparisons comparisons}]
    (when report-path (spit report-path (pr-str report)))
    (prn report)
    (when (and enforce? (not passed))
      (System/exit 1))))
