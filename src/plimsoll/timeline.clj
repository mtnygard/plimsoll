(ns plimsoll.timeline
  "Optional mapping between relative simulation time and civil time."
  (:import [java.time Duration Instant OffsetDateTime ZoneId]
           [java.time.format DateTimeParseException]))

(def seconds-per-unit
  {:milliseconds 0.001
   :seconds 1.0
   :minutes 60.0
   :hours 3600.0})

(defn normalize-start-time [value]
  (when value
    (when-not (string? value)
      (throw (ex-info ":start-time must be an ISO-8601 string with an offset"
                      {:value value})))
    (try
      (str (.toInstant (OffsetDateTime/parse value)))
      (catch DateTimeParseException error
        (throw (ex-info ":start-time must be an ISO-8601 instant such as 2026-07-20T13:00:00Z"
                        {:value value} error))))))

(defn normalize-zone [value]
  (when value
    (when-not (string? value)
      (throw (ex-info ":display-time-zone must be an IANA time-zone string"
                      {:value value})))
    (try
      (str (ZoneId/of value))
      (catch Exception error
        (throw (ex-info ":display-time-zone must name an IANA time zone"
                        {:value value} error))))))

(defn normalize-unit [value]
  (let [unit (or value :seconds)]
    (when-not (contains? seconds-per-unit unit)
      (throw (ex-info ":time-unit must be :milliseconds, :seconds, :minutes, or :hours"
                      {:value value})))
    unit))

(defn timeline
  "Validate and normalize timeline settings."
  [{:keys [start-time display-time-zone time-unit]}]
  (let [start (normalize-start-time start-time)
        zone (normalize-zone display-time-zone)
        unit (normalize-unit time-unit)]
    {:start-time start
     :display-time-zone (or zone (when start "UTC"))
     :time-unit unit
     :seconds-per-unit (get seconds-per-unit unit)}))

(defn absolute-time
  "Return an ISO instant at relative time, or nil without a wall-clock origin."
  [timeline-value relative-time]
  (when-let [start (:start-time timeline-value)]
    (let [nanos (long (Math/round (* (double relative-time)
                                     (double (:seconds-per-unit timeline-value))
                                     1.0e9)))]
      (str (.plus (Instant/parse start) (Duration/ofNanos nanos))))))
