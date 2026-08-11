(ns plimsoll.test-runner
  (:require [plimsoll.acceptance-test]
            [plimsoll.agent-test]
            [plimsoll.connector-test]
            [plimsoll.core-test]
            [plimsoll.dynatrace-notebook-test]
            [plimsoll.gui-test]
            [plimsoll.layered-solver-test]
            [plimsoll.model-test]
            [plimsoll.otel-test]
            [plimsoll.performance-test]
            [plimsoll.runner-test]
            [plimsoll.simulation-test]
            [plimsoll.study-test]
            [plimsoll.study-runner-test]
            [plimsoll.study-web-test]
            [clojure.test :as test]))

(defn -main [& _]
  (let [{:keys [fail error]} (test/run-tests 'plimsoll.core-test
                                             'plimsoll.agent-test
                                             'plimsoll.connector-test
                                             'plimsoll.dynatrace-notebook-test
                                             'plimsoll.gui-test
                                             'plimsoll.layered-solver-test
                                             'plimsoll.model-test
                                             'plimsoll.otel-test
                                             'plimsoll.performance-test
                                             'plimsoll.runner-test
                                             'plimsoll.simulation-test
                                             'plimsoll.study-test
                                             'plimsoll.study-runner-test
                                             'plimsoll.study-web-test
                                             'plimsoll.acceptance-test)]
    (when (pos? (+ fail error))
      (System/exit 1))))
