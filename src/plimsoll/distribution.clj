(ns plimsoll.distribution
  "Curve-parameterized nonnegative simulation distributions."
  (:require [plimsoll.curve :as curve])
  (:import [org.apache.commons.rng.sampling.distribution ZigguratSampler$Exponential
                                                           ZigguratSampler$NormalizedGaussian]))

(def supported #{:deterministic :exponential :uniform :normal :lognormal})

(defn samplers [rng]
  {:exponential (ZigguratSampler$Exponential/of rng)
   :normal (ZigguratSampler$NormalizedGaussian/of rng)})

(defn- compile-param [spec key required?]
  (if (contains? spec key)
    (curve/compile (get spec key))
    (when required?
      (throw (ex-info (str "Distribution requires " key) {:parameter key :spec spec})))))

(defn compile-distribution
  "Compile a distribution spec. Context is :interarrival or :duration."
  [spec context]
  (when-not (map? spec)
    (throw (ex-info "Distribution must be a map" {:spec spec})))
  (let [kind (:distribution spec)]
    (when-not (contains? supported kind)
      (throw (ex-info "Unsupported distribution" {:distribution kind})))
    (case kind
      :deterministic
      {:distribution kind :value (compile-param spec :value true) :context context}

      :exponential
      (cond
        (and (contains? spec :rate) (contains? spec :mean))
        (throw (ex-info "Exponential distribution accepts :rate or :mean, not both" {:spec spec}))

        (contains? spec :rate)
        {:distribution kind :rate (compile-param spec :rate true) :context context}

        (contains? spec :mean)
        {:distribution kind :mean (compile-param spec :mean true) :context context}

        :else
        (throw (ex-info "Exponential distribution requires :rate or :mean" {:spec spec})))

      :uniform
      {:distribution kind
       :min (compile-param spec :min true)
       :max (compile-param spec :max true)
       :context context}

      (:normal :lognormal)
      {:distribution kind
       :mean (compile-param spec :mean true)
       :stddev (compile-param spec :stddev true)
       :context context})))

(defn- param [compiled key time]
  (curve/eval-at (get compiled key) time))

(defn validate-at!
  "Validate distribution parameters at a particular time and return compiled."
  [compiled time]
  (let [kind (:distribution compiled)
        context (:context compiled)]
    (case kind
      :deterministic
      (let [v (param compiled :value time)]
        (when (or (neg? v) (and (= context :interarrival) (zero? v)))
          (throw (ex-info "Deterministic sample parameter is outside its domain"
                          {:time time :value v :context context}))))

      :exponential
      (if (:rate compiled)
        (let [rate (param compiled :rate time)]
          (when (or (neg? rate) (and (= context :duration) (zero? rate)))
            (throw (ex-info (if (= context :duration)
                              "Duration exponential rate must be positive"
                              "Exponential rate must be non-negative")
                            {:time time :rate rate :context context}))))
        (let [mean (param compiled :mean time)]
          (when-not (pos? mean)
            (throw (ex-info "Exponential mean must be positive"
                            {:time time :mean mean})))))

      :uniform
      (let [minimum (param compiled :min time)
            maximum (param compiled :max time)]
        (when (or (neg? minimum) (< maximum minimum)
                  (and (= context :interarrival) (zero? maximum)))
          (throw (ex-info "Uniform bounds are outside their domain"
                          {:time time :min minimum :max maximum :context context}))))

      (:normal :lognormal)
      (let [mean (param compiled :mean time)
            stddev (param compiled :stddev time)]
        (when (or (neg? mean) (neg? stddev)
                  (and (= kind :lognormal) (zero? mean) (pos? stddev))
                  (and (= context :interarrival) (zero? mean) (zero? stddev)))
          (throw (ex-info "Distribution mean/stddev are outside their domain"
                          {:time time :mean mean :stddev stddev :distribution kind})))))
    compiled))

(defn change-times
  "Return all declared parameter change times for a compiled distribution."
  [compiled]
  (->> (dissoc compiled :distribution :context)
       vals
       (mapcat curve/change-times)
       distinct
       sort
       vec))

(defn rate-at
  "Return the instantaneous exponential rate, or nil for another family."
  [compiled time]
  (when (= :exponential (:distribution compiled))
    (validate-at! compiled time)
    (if (:rate compiled)
      (param compiled :rate time)
      (/ 1.0 (param compiled :mean time)))))

(defn sample
  "Draw one nonnegative value from a compiled distribution."
  [compiled sampler-set rng time]
  (validate-at! compiled time)
  (case (:distribution compiled)
    :deterministic (param compiled :value time)

    :exponential
    (let [unit (.sample ^ZigguratSampler$Exponential (:exponential sampler-set))]
      (if-let [rate (:rate compiled)]
        (let [r (curve/eval-at rate time)]
          (if (zero? r) Double/POSITIVE_INFINITY (/ unit r)))
        (* unit (param compiled :mean time))))

    :uniform
    (let [minimum (param compiled :min time)
          maximum (param compiled :max time)]
      (+ minimum (* (.nextDouble rng) (- maximum minimum))))

    :normal
    (let [mean (param compiled :mean time)
          stddev (param compiled :stddev time)]
      (if (zero? stddev)
        mean
        (loop [attempt 0]
          (when (= attempt 10000)
            (throw (ex-info "Could not draw a nonnegative normal sample"
                            {:time time :mean mean :stddev stddev})))
          (let [value (+ mean (* stddev
                                 (.sample ^ZigguratSampler$NormalizedGaussian
                                          (:normal sampler-set))))]
            (if (neg? value) (recur (inc attempt)) value)))))

    :lognormal
    (let [mean (param compiled :mean time)
          stddev (param compiled :stddev time)]
      (cond
        (zero? mean) 0.0
        (zero? stddev) mean
        :else
        (let [variance (* stddev stddev)
              sigma2 (Math/log (+ 1.0 (/ variance (* mean mean))))
              mu (- (Math/log mean) (/ sigma2 2.0))
              z (.sample ^ZigguratSampler$NormalizedGaussian (:normal sampler-set))]
          (Math/exp (+ mu (* (Math/sqrt sigma2) z))))))))
