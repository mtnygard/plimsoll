(ns plimsoll.study-test
  (:require [plimsoll.study :as study]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]])
  (:import [java.nio.file Files LinkOption Path]))

(defn with-temp-study [f]
  (let [root (Files/createTempDirectory
              "plimsoll-study-test-"
              (make-array java.nio.file.attribute.FileAttribute 0))]
    (try
      (f (.toFile root))
      (finally
        (when (Files/exists root (make-array LinkOption 0))
          (with-open [paths (Files/walk root
                                       (make-array java.nio.file.FileVisitOption 0))]
            (doseq [path (reverse (vec (.toList paths)))]
              (Files/deleteIfExists path))))))))

(deftest studies-are-versioned-and-content-address-imports-are-reused
  (with-temp-study
    (fn [root]
      (let [source (io/file root "source.jsonl")]
        (spit source "{\"resourceSpans\":[]}\n")
        (let [manifest (study/init-study! root "checkout" "Checkout study")
              first-import (study/preserve-import! root source :otel-traces {})
              revision-after-first (:revision (study/read-manifest root))
              duplicate (study/preserve-import! root source :otel-traces {})]
          (is (= 0 (:revision manifest)))
          (is (= (:id first-import) (:id duplicate)))
          (is (= revision-after-first
                 (:revision (study/read-manifest root))))
          (is (.startsWith (:path first-import) "imports/"))
          (is (true? (:valid (study/validate-study root))))
          (is (every? #(.isDirectory (io/file root %))
                      study/study-directories)))))))

(deftest artifact-paths-cannot-escape-a-study
  (with-temp-study
    (fn [root]
      (study/init-study! root "safe" nil)
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"escapes"
                            (study/resolve-path root "../outside.edn"))))))

(deftest immutable-artifacts-and-revision-conflicts-are-enforced
  (with-temp-study
    (fn [root]
      (study/init-study! root "revisions" nil)
      (let [evidence {:plimsoll.evidence/schema-version 1
                      :observations [] :diagnostics []}
            descriptor (study/save-edn-artifact! root :evidence evidence [])
            old-revision 0]
        (is (= "evidence-001" (:id descriptor)))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"changed"
             (study/save-edn-artifact! root :assumptions
                                       {:plimsoll.assumptions/schema-version 1
                                        :base-discovery "none"
                                        :decisions []}
                                       [] old-revision)))
        (is (true? (:valid (study/validate-study root))))))))
