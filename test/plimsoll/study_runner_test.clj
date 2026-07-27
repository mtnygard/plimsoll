(ns plimsoll.study-runner-test
  (:require [plimsoll.study-runner :as runner]
            [plimsoll.study-test :refer [with-temp-study]]
            [clojure.test :refer [deftest is]]))

(deftest cli-contract-uses-structured-results-and-documented-exit-codes
  (with-temp-study
    (fn [root]
      (let [path (.getAbsolutePath root)
            initialized (runner/execute ["init" "--study" path
                                         "--id" "cli-study"])
            status (runner/execute ["status" "--study" path])
            conflict (runner/execute ["init" "--study" path
                                      "--id" "duplicate"])
            invalid (runner/execute ["unknown" "--study" path])]
        (is (= 0 (:exit-code initialized)))
        (is (= "cli-study" (get-in initialized [:output :study])))
        (is (= 0 (:exit-code status)))
        (is (= 2 (:exit-code conflict)))
        (is (= 2 (:exit-code invalid)))))))
