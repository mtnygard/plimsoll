(ns cljpdq.test-runner
  (:require [cljpdq.acceptance-test]
            [cljpdq.agent-test]
            [cljpdq.connector-test]
            [cljpdq.core-test]
            [cljpdq.gui-test]
            [cljpdq.model-test]
            [cljpdq.otel-test]
            [cljpdq.runner-test]
            [cljpdq.simulation-test]
            [cljpdq.study-test]
            [cljpdq.study-runner-test]
            [cljpdq.study-web-test]
            [clojure.test :as test]))

(defn -main [& _]
  (let [{:keys [fail error]} (test/run-tests 'cljpdq.core-test
                                             'cljpdq.agent-test
                                             'cljpdq.connector-test
                                             'cljpdq.gui-test
                                             'cljpdq.model-test
                                             'cljpdq.otel-test
                                             'cljpdq.runner-test
                                             'cljpdq.simulation-test
                                             'cljpdq.study-test
                                             'cljpdq.study-runner-test
                                             'cljpdq.study-web-test
                                             'cljpdq.acceptance-test)]
    (when (pos? (+ fail error))
      (System/exit 1))))
