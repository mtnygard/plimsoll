(ns cljpdq.test-runner
  (:require [cljpdq.acceptance-test]
            [cljpdq.core-test]
            [cljpdq.gui-test]
            [cljpdq.model-test]
            [cljpdq.runner-test]
            [cljpdq.simulation-test]
            [clojure.test :as test]))

(defn -main [& _]
  (let [{:keys [fail error]} (test/run-tests 'cljpdq.core-test
                                             'cljpdq.gui-test
                                             'cljpdq.model-test
                                             'cljpdq.runner-test
                                             'cljpdq.simulation-test
                                             'cljpdq.acceptance-test)]
    (when (pos? (+ fail error))
      (System/exit 1))))
