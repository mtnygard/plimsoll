(ns plimsoll.acceptance
  "Numerical acceptance harness for comparing Plimsoll output against PDQ
  catalog examples encoded as EDN fixtures."
  (:require [plimsoll.core :as pdq]
            [clojure.edn :as edn]
            [clojure.java.io :as io]))

(def default-tolerance
  {:absolute 1.0e-6
   :relative 1.0e-6})

(defn read-catalog
  "Read a PDQ catalog fixture EDN file."
  [path]
  (with-open [reader (java.io.PushbackReader. (io/reader path))]
    (edn/read {:eof nil} reader)))

(defn numeric-leaves
  "Return `[path value]` pairs for numeric leaves in a nested map/vector."
  ([x] (numeric-leaves [] x))
  ([path x]
   (cond
     (number? x) [[path (double x)]]
     (map? x) (mapcat (fn [[k v]] (numeric-leaves (conj path k) v)) x)
     (vector? x) (mapcat (fn [[i v]] (numeric-leaves (conj path i) v))
                         (map-indexed vector x))
     :else [])))

(defn- numbered-resources
  [prefix n]
  (mapv #(pdq/resource (keyword (str prefix %))) (range 1 (inc n))))

(defn- numbered-demands
  [prefix n visits service-time]
  (into {}
        (for [i (range 1 (inc n))]
          [(keyword (str prefix i))
           {:visits visits :service-time service-time}])))

(defn build-catalog-model
  "Build loop-heavy PDQ demo models from compact fixture descriptors."
  [{:keys [kind] :as spec}]
  (case kind
    :dbcluster
    (let [{:keys [users think sfep sbep sdsu nfep nbep ndsu]} spec
          resources (vec (concat (numbered-resources "FEP" nfep)
                                 (numbered-resources "BEP" nbep)
                                 (numbered-resources "DSU" ndsu)))
          demands (merge (numbered-demands "FEP" nfep (/ 1.0 nfep) sfep)
                         (numbered-demands "BEP" nbep (/ 1.0 nbep) sbep)
                         (numbered-demands "DSU" ndsu (/ 1.0 ndsu) sdsu))]
      (pdq/model :pdq-demo-dbcluster
                 resources
                 [(pdq/closed-class :query users think demands)]))

    :moreq
    (let [{:keys [clients queues think service-time]} spec
          resources (numbered-resources "n" queues)
          demands (into {}
                        (for [i (range 1 (inc queues))]
                          [(keyword (str "n" i)) service-time]))]
      (pdq/model (keyword (str "pdq-demo-moreq-" queues "-" clients))
                 resources
                 [(pdq/closed-class :tasks clients think demands)]))

    :morez
    (let [{:keys [clients think service-time]} spec]
      (pdq/model (keyword (str "pdq-demo-morez-" clients "-" think))
                 [(pdq/resource :n1)
                  (pdq/resource :n2)
                  (pdq/resource :n3)]
                 [(pdq/closed-class :w clients think
                                    {:n1 service-time
                                     :n2 service-time
                                     :n3 service-time})]))

    :diskoptim
    (let [{:keys [fast-fraction io-rate fast-service slow-service]} spec]
      (pdq/model (keyword (str "pdq-demo-diskoptim-" fast-fraction))
                 [(pdq/resource :FastDisk)
                  (pdq/resource :SlowDisk)]
                 [(pdq/open-class :fastIOs (* io-rate fast-fraction)
                                  {:FastDisk fast-service})
                  (pdq/open-class :slowIOs (* io-rate (- 1.0 fast-fraction))
                                  {:SlowDisk slow-service})]))

    :vmware
    (let [{:keys [vm-guests-hi vm-guests-lo shares-hi shares-lo cpu-time]} spec
          shares-pool (+ (* vm-guests-hi shares-hi)
                         (* vm-guests-lo shares-lo))
          prop-hi (/ shares-hi shares-pool)
          prop-lo (/ shares-lo shares-pool)
          hi-resources (numbered-resources "VMhi" vm-guests-hi)
          lo-resources (numbered-resources "VMlo" vm-guests-lo)
          hi-classes (mapv (fn [i]
                             (pdq/closed-class
                              (keyword (str "gzipHi" i))
                              1 0.0
                              {(keyword (str "VMhi" i)) (/ cpu-time prop-hi)}))
                           (range 1 (inc vm-guests-hi)))
          lo-classes (mapv (fn [i]
                             (pdq/closed-class
                              (keyword (str "gzipLo" i))
                              1 0.0
                              {(keyword (str "VMlo" i)) (/ cpu-time prop-lo)}))
                           (range 1 (inc vm-guests-lo)))]
      (pdq/model :pdq-demo-vmware
                 (vec (concat hi-resources lo-resources))
                 (vec (concat hi-classes lo-classes))))))

(defn- example-model
  [example]
  (if-let [builder (:model-builder example)]
    (build-catalog-model builder)
    (:model example)))

(defn within-tolerance?
  [expected actual {:keys [absolute relative]}]
  (let [delta (abs (- expected actual))
        allowed (max absolute (* relative (abs expected)))]
    (<= delta allowed)))

(defn compare-example
  "Solve one catalog example and compare it with its expected PDQ metrics."
  [example]
  (let [tolerance (merge default-tolerance (:tolerance example))
        solution (pdq/solve (example-model example))
        expected (:expected example)
        checks (numeric-leaves expected)
        failures
        (vec
         (keep (fn [[path expected-value]]
                 (let [actual (get-in solution path ::missing)]
                   (cond
                     (= ::missing actual)
                     {:path path
                      :expected expected-value
                      :actual :missing
                      :reason :missing-actual-value}

                     (not (number? actual))
                     {:path path
                      :expected expected-value
                      :actual actual
                      :reason :actual-not-numeric}

                     (not (within-tolerance? expected-value
                                             (double actual)
                                             tolerance))
                     {:path path
                      :expected expected-value
                      :actual (double actual)
                      :delta (abs (- expected-value (double actual)))
                      :reason :outside-tolerance})))
               checks))]
    {:id (:id example)
     :source (:source example)
     :method (:method solution)
     :stable? (:stable? solution)
     :approximate? (:approximate? solution false)
     :checks (count checks)
     :failures failures
     :passed? (empty? failures)}))

(defn compare-catalog
  "Compare every example in a catalog map."
  [catalog]
  (let [examples (:examples catalog)
        results (mapv compare-example examples)]
    {:catalog (:catalog catalog)
     :source (:source catalog)
     :example-count (count examples)
     :check-count (reduce + (map :checks results))
     :failure-count (reduce + (map #(count (:failures %)) results))
     :results results
     :passed? (and (seq examples)
                   (every? :passed? results))}))
