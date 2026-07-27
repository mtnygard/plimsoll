(ns plimsoll.curve
  "Safe, composable functions of simulation time."
  (:refer-clojure :exclude [compile]))

(defprotocol TimeCurve
  (value-at [curve time] "Return the curve value at simulation time.")
  (change-times [curve] "Return known discontinuity/keyframe times."))

(defrecord ConstantCurve [value]
  TimeCurve
  (value-at [_ _] value)
  (change-times [_] []))

(defrecord FunctionCurve [f]
  TimeCurve
  (value-at [_ time] (f time))
  (change-times [_] []))

(defrecord KeyframeCurve [points interpolation]
  TimeCurve
  (value-at [_ time]
    (let [t (double time)
          first-point (first points)
          last-point (peek points)]
      (cond
        (<= t (double (first first-point))) (double (second first-point))
        (>= t (double (first last-point))) (double (second last-point))
        :else
        (let [[[t0 v0] [t1 v1]]
              (first (filter (fn [[[a _] [b _]]]
                               (and (<= (double a) t) (< t (double b))))
                             (partition 2 1 points)))]
          (if (= :step interpolation)
            (double v0)
            (let [fraction (/ (- t (double t0)) (- (double t1) (double t0)))]
              (+ (double v0) (* fraction (- (double v1) (double v0))))))))))
  (change-times [_] (mapv (comp double first) points)))

(defrecord SineCurve [offset amplitude period phase]
  TimeCurve
  (value-at [_ time]
    (let [period-value (double (value-at period time))]
      (when-not (and (Double/isFinite period-value) (pos? period-value))
        (throw (ex-info "Sine period must remain positive and finite"
                        {:time (double time) :period period-value})))
      (+ (value-at offset time)
         (* (value-at amplitude time)
            (Math/sin (* 2.0 Math/PI
                         (/ (+ (double time) (value-at phase time))
                            period-value)))))))
  (change-times [_]
    (->> [offset amplitude period phase] (mapcat change-times) distinct sort vec)))

(defrecord PulseCurve [start end low high]
  TimeCurve
  (value-at [_ time]
    (value-at (if (and (<= start (double time)) (< (double time) end)) high low) time))
  (change-times [_]
    (->> (concat [start end] (change-times low) (change-times high)) distinct sort vec)))

(defrecord ComposeCurve [op args]
  TimeCurve
  (value-at [_ time]
    (let [xs (mapv #(double (value-at % time)) args)]
      (case op
        :add (reduce + 0.0 xs)
        :subtract (reduce - xs)
        :multiply (reduce * 1.0 xs)
        :divide (reduce / xs)
        :min (apply min xs)
        :max (apply max xs)
        :clamp (let [[x lower upper] xs]
                 (when (> lower upper)
                   (throw (ex-info "Clamp lower bound must not exceed upper bound"
                                   {:time (double time) :lower lower :upper upper})))
                 (min upper (max lower x))))))
  (change-times [_] (->> args (mapcat change-times) distinct sort vec)))

(defn constant [value]
  (when-not (and (number? value) (Double/isFinite (double value)))
    (throw (ex-info "Curve constants must be finite numbers" {:value value})))
  (->ConstantCurve (double value)))

(defn- require-number [value label]
  (when-not (and (number? value) (Double/isFinite (double value)))
    (throw (ex-info (str label " must be a finite number") {:value value})))
  (double value))

(declare compile)

(defn keyframes
  ([points] (keyframes points :linear))
  ([points interpolation]
   (when-not (#{:linear :step} interpolation)
     (throw (ex-info "Keyframe interpolation must be :linear or :step"
                     {:interpolation interpolation})))
   (when-not (and (vector? points) (seq points))
     (throw (ex-info "Keyframes require a non-empty vector of [time value] points" {})))
   (let [normalized (mapv (fn [point]
                            (when-not (and (vector? point) (= 2 (count point)))
                              (throw (ex-info "Every keyframe must be [time value]" {:point point})))
                            [(require-number (first point) "Keyframe time")
                             (require-number (second point) "Keyframe value")])
                          points)
         times (mapv first normalized)]
     (when (some neg? times)
       (throw (ex-info "Keyframe times must be non-negative" {:times times})))
     (when-not (apply < times)
       (throw (ex-info "Keyframe times must be strictly increasing" {:times times})))
     (->KeyframeCurve normalized interpolation))))

(defn sine [{:keys [offset amplitude period phase]
             :or {offset 0.0 amplitude 1.0 phase 0.0}}]
  (let [curve (->SineCurve (compile offset) (compile amplitude)
                           (compile period) (compile phase))]
    (when-not (pos? (double (value-at (:period curve) 0.0)))
      (throw (ex-info "Sine period must be positive" {:period period})))
    curve))

(defn pulse [{:keys [start end low high] :or {low 0.0 high 1.0}}]
  (let [start (require-number start "Pulse start")
        end (require-number end "Pulse end")]
    (when-not (and (not (neg? start)) (< start end))
      (throw (ex-info "Pulse times must be non-negative and start before end"
                      {:start start :end end})))
    (->PulseCurve start end (compile low) (compile high))))

(defn compose [op args]
  (when-not (#{:add :subtract :multiply :divide :min :max :clamp} op)
    (throw (ex-info "Unsupported curve composition operation" {:op op})))
  (when-not (and (vector? args)
                 (case op
                   :clamp (= 3 (count args))
                   (:subtract :divide) (<= 2 (count args))
                   (seq args)))
    (throw (ex-info "Curve composition has the wrong number of arguments"
                    {:op op :args args})))
  (->ComposeCurve op (mapv compile args)))

(defn compile
  "Compile a scalar, safe data DSL value, TimeCurve, or function into a TimeCurve."
  [value]
  (cond
    (satisfies? TimeCurve value) value
    (number? value) (constant value)
    (fn? value) (->FunctionCurve value)
    (map? value)
    (case (:curve value)
      :keyframes (keyframes (:points value) (:interpolation value :linear))
      :sine (sine value)
      :pulse (pulse value)
      :compose (compose (:op value) (:args value))
      (throw (ex-info "Unknown curve form" {:curve (:curve value)})))
    :else (throw (ex-info "Expected a number, curve form, TimeCurve, or function"
                          {:value value}))))

(defn eval-at
  "Evaluate a curve and require a finite numeric result."
  [curve time]
  (let [value (value-at (compile curve) (double time))]
    (when-not (and (number? value) (Double/isFinite (double value)))
      (throw (ex-info "Curve produced a non-finite numeric value"
                      {:time (double time) :value value})))
    (double value)))

(defn stepwise?
  "True when a curve has only constant/stepwise behavior and declared changes."
  [value]
  (cond
    (number? value) true
    (instance? ConstantCurve value) true
    (instance? KeyframeCurve value) (= :step (:interpolation value))
    (instance? PulseCurve value) (and (stepwise? (:low value))
                                      (stepwise? (:high value)))
    (instance? ComposeCurve value) (every? stepwise? (:args value))
    (instance? FunctionCurve value) false
    (and (map? value) (= :keyframes (:curve value))) (= :step (:interpolation value :linear))
    (and (map? value) (= :pulse (:curve value))) (and (stepwise? (:low value 0.0))
                                                      (stepwise? (:high value 1.0)))
    (and (map? value) (= :compose (:curve value))) (every? stepwise? (:args value))
    (satisfies? TimeCurve value) (boolean (seq (change-times value)))
    :else false))
