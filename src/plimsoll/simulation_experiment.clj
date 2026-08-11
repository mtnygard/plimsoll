(ns plimsoll.simulation-experiment
  "Deterministic parallel replications, confidence intervals, and precision stopping."
  (:require [plimsoll.random :as random]
            [plimsoll.simulation :as simulation])
  (:import [java.util.concurrent Callable Executors Future TimeUnit]))

(def ^:private experiment-option-keys
  [:replications :min-replications :threads :confidence :relative-error])

(defn- finite-positive? [value]
  (and (number? value) (Double/isFinite (double value)) (pos? (double value))))

(defn- inverse-normal
  "Acklam's approximation for the inverse standard-normal CDF."
  [p]
  (let [a [-3.969683028665376e1 2.209460984245205e2 -2.759285104469687e2
           1.383577518672690e2 -3.066479806614716e1 2.506628277459239]
        b [-5.447609879822406e1 1.615858368580409e2 -1.556989798598866e2
           6.680131188771972e1 -1.328068155288572e1]
        c [-7.784894002430293e-3 -3.223964580411365e-1 -2.400758277161838
           -2.549732539343734 4.374664141464968 2.938163982698783]
        d [7.784695709041462e-3 3.224671290700398e-1 2.445134137142996
           3.754408661907416]
        poly (fn [coefficients x]
               (reduce (fn [result coefficient] (+ (* result x) coefficient))
                       0.0 coefficients))
        low 0.02425
        high (- 1.0 low)]
    (cond
      (< p low)
      (let [q (Math/sqrt (* -2.0 (Math/log p)))]
        (/ (poly c q) (+ (* (poly d q) q) 1.0)))

      (> p high)
      (let [q (Math/sqrt (* -2.0 (Math/log (- 1.0 p))))]
        (- (/ (poly c q) (+ (* (poly d q) q) 1.0))))

      :else
      (let [q (- p 0.5)
            r (* q q)]
        (/ (* (poly a r) q) (+ (* (poly b r) r) 1.0))))))

(defn- student-critical [confidence sample-count]
  (let [df-index (max 1 (dec sample-count))
        t95 [nil 12.706204736 4.30265273 3.182446305 2.776445105
             2.570581836 2.446911851 2.364624252 2.306004135 2.262157163
             2.228138852 2.20098516 2.17881283 2.160368656 2.144786688
             2.131449546 2.119905299 2.109815578 2.10092204 2.093024054
             2.085963447 2.079613845 2.073873068 2.06865761 2.063898562
             2.059538553 2.055529439 2.051830516 2.048407142 2.045229642
             2.042272456]
        table-value (when (and (< (Math/abs (- confidence 0.95)) 1.0e-12)
                               (< df-index (count t95)))
                      (nth t95 df-index))
        z (inverse-normal (+ 0.5 (/ (double confidence) 2.0)))
        df (double df-index)
        z2 (* z z)
        z3 (* z2 z)
        z5 (* z3 z2)
        z7 (* z5 z2)]
    (or table-value
        ;; Cornish-Fisher expansion converges rapidly outside the small-sample
        ;; range covered by the exact, commonly used 95% table above.
        (+ z
           (/ (+ z3 z) (* 4.0 df))
           (/ (+ (* 5.0 z5) (* 16.0 z3) (* 3.0 z)) (* 96.0 df df))
           (/ (+ (* 3.0 z7) (* 19.0 z5) (* 17.0 z3) (* -15.0 z))
              (* 384.0 df df df))))))

(defn- mean [values]
  (when (seq values) (/ (reduce + 0.0 values) (double (count values)))))

(defn- mean-value [values]
  (let [present (remove nil? values)
        first-value (first present)]
    (cond
      (empty? present) nil
      (every? number? present) (mean present)
      (every? map? present)
      (into (empty first-value)
            (for [key (keys first-value)]
              [key (mean-value (map #(get % key) present))]))
      (apply = present) first-value
      :else first-value)))

(defn- interval [values confidence]
  (let [values (vec (filter number? values))
        n (count values)
        average (mean values)
        variance (if (> n 1)
                   (/ (reduce + 0.0 (map #(let [d (- (double %) average)] (* d d)) values))
                      (double (dec n)))
                   0.0)
        standard-error (if (pos? n) (/ (Math/sqrt variance) (Math/sqrt n)) 0.0)
        half-width (if (> n 1)
                     (* (student-critical confidence n) standard-error)
                     ##Inf)
        relative-half-width (cond
                              (and (zero? (double (or average 0.0)))
                                   (zero? half-width)) 0.0
                              (zero? (double (or average 0.0))) ##Inf
                              :else (/ half-width (Math/abs (double average))))]
    {:n n :mean average :standard-error standard-error
     :half-width half-width :relative-half-width relative-half-width
     :lower (when (Double/isFinite half-width) (- average half-width))
     :upper (when (Double/isFinite half-width) (+ average half-width))}))

(defn- precision-report [results confidence target min-replications]
  (let [class-ids (keys (get-in (first results) [:summary :classes]))
        metrics
        (into {}
              (for [class-id class-ids]
                [class-id
                 (into {}
                       (for [metric [:throughput :response-time]
                             :let [values (keep #(get-in % [:summary :classes class-id metric])
                                                results)]
                             :when (seq values)]
                         [metric (interval values confidence)]))]))
        intervals (mapcat vals (vals metrics))
        met? (and target
                  (>= (count results) min-replications)
                  (seq intervals)
                  (every? #(<= (:relative-half-width %) target) intervals))]
    {:confidence confidence
     :relative-error-target target
     :minimum-replications min-replications
     :met? (boolean met?)
     :metrics {:classes metrics}}))

(defn- sum-work [results]
  (let [keys* (keys (:engine-work (first results)))]
    (into {} (for [key keys*] [key (reduce + 0 (map #(get-in % [:engine-work key] 0) results))]))))

(defn- aggregate [model-value base-seed seeds results requested threads confidence
                  target min-replications stop-reason]
  (let [complete-results (vec (filter :complete? results))
        measured (if (seq complete-results) complete-results results)
        template (first measured)
        precision (precision-report measured confidence target min-replications)
        completed (count complete-results)
        success? (if target (:met? precision) (= completed requested))]
    (-> template
        (assoc :method :independent-replications
               :complete? (boolean success?)
               :stop-reason stop-reason
               :rng {:algorithm random/algorithm
                     :library "Apache Commons RNG"
                     :library-version random/library-version
                     :seed base-seed
                     :derivation "SHA-256(plimsoll/replication/v1, base-seed, index)"
                     :replication-seeds seeds}
               :events-processed (reduce + 0 (map :events-processed results))
               :summary (mean-value (map :summary measured))
               :series (mean-value (map :series measured))
               :engine-work (sum-work measured)
               :precision precision
               :replications {:requested requested
                              :completed completed
                              :attempted (count results)
                              :threads threads})
        (update :warnings into
                (when-not success?
                  [{:code :experiment-incomplete
                    :message "Replication experiment stopped before its requested criterion"
                    :reason stop-reason}])))))

(defn run
  "Run independent replications. Results are aggregated in replication-index
  order, so scheduling and thread completion order cannot affect output."
  [model-value options]
  (let [base-seed (random/normalize-seed
                   (or (:seed options) (:seed model-value) (random/generate-seed)))
        target (:relative-error options)
        requested (long (or (:replications options) (if target 30 1)))
        min-replications (long (or (:min-replications options) (if target 5 requested)))
        threads (long (or (:threads options)
                          (min requested (.availableProcessors (Runtime/getRuntime)))))
        confidence (double (or (:confidence options) 0.95))
        max-wall-time-ms (:max-wall-time-ms options)
        started (System/nanoTime)
        deadline (if max-wall-time-ms
                   (+ started (long (* 1.0e6 (double max-wall-time-ms))))
                   Long/MAX_VALUE)
        run-options (apply dissoc options experiment-option-keys)
        executor (Executors/newFixedThreadPool (int threads))]
    (when-not (and (pos? requested) (pos? min-replications)
                   (<= min-replications requested) (pos? threads)
                   (< 0.0 confidence 1.0)
                   (or (nil? target) (finite-positive? target)))
      (throw (ex-info "Invalid replication experiment settings"
                      {:code :invalid-experiment-settings})))
    (try
      (loop [next-index 0 results [] seeds []]
        (let [precision (when (seq results)
                          (precision-report (filterv :complete? results)
                                            confidence target min-replications))
              deadline? (>= (System/nanoTime) deadline)
              done? (or (= next-index requested)
                        (and target (:met? precision))
                        (and (pos? next-index) deadline?)
                        (some #(not (:complete? %)) results))]
          (if done?
            (let [reason (cond
                           (and target (:met? precision)) :precision-reached
                           deadline? :wall-time-budget
                           (some #(not (:complete? %)) results) (:stop-reason (last results))
                           :else :replication-count)]
              (aggregate model-value base-seed seeds results requested threads confidence
                         target min-replications reason))
            (let [wave-size (min threads (- requested next-index))
                  indices (range next-index (+ next-index wave-size))
                  wave-seeds (mapv #(random/derive-seed base-seed %) indices)
                  remaining-ms (when max-wall-time-ms
                                 (max 0.0 (/ (- deadline (System/nanoTime)) 1.0e6)))
                  futures
                  (mapv (fn [replication-seed]
                          (.submit executor
                                   ^Callable
                                   (reify Callable
                                     (call [_]
                                       (simulation/simulate
                                        model-value
                                        (cond-> (assoc run-options :seed replication-seed)
                                          remaining-ms
                                          (assoc :max-wall-time-ms remaining-ms)))))))
                        wave-seeds)
                  wave-results (mapv #(.get ^Future %) futures)]
              (recur (+ next-index wave-size)
                     (into results wave-results)
                     (into seeds wave-seeds))))))
      (finally
        (.shutdownNow executor)
        (.awaitTermination executor 250 TimeUnit/MILLISECONDS)))))
