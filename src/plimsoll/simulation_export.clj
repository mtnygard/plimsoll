(ns plimsoll.simulation-export
  "Wire, CSV, and PNG renderers for simulation results."
  (:require [plimsoll.json :as json]
            [plimsoll.timeline :as timeline]
            [clojure.string :as str])
  (:import [java.awt BasicStroke Color Font RenderingHints]
           [java.awt.image BufferedImage]
           [java.io File]
           [javax.imageio IIOImage ImageIO ImageTypeSpecifier]
           [javax.imageio.metadata IIOMetadataNode]
           [javax.imageio.stream FileImageOutputStream]))

(defn- identifier [value]
  (cond (keyword? value) (name value) (symbol? value) (name value) :else (str value)))

(defn- metric-wire [metrics]
  (cond-> {:throughput (:throughput metrics)
           :responseTime (:response-time metrics)
           :queueLength (:queue-length metrics)
           :arrivalRate (:arrival-rate metrics)
           :residenceTime (:residence-time metrics)
           :utilization (:utilization metrics)
           :utilizationPerServer (:utilization-per-server metrics)
           :responseTimeSla (:response-time-sla metrics)
           :slaMet (:sla-met metrics)}
    (:classes metrics)
    (assoc :classes (into (sorted-map)
                          (for [[id value] (:classes metrics)]
                            [(identifier id) (metric-wire value)])))))

(defn- scopes-wire [scopes]
  (cond->
   {:classes (into (sorted-map)
                   (for [[id value] (:classes scopes)]
                     [(identifier id) (metric-wire value)]))
    :nodes (into (sorted-map)
                 (for [[id value] (:nodes scopes)]
                   [(identifier id) (metric-wire value)]))}
    (contains? scopes :tasks)
    (assoc :tasks (into (sorted-map)
                        (for [[id value] (:tasks scopes)]
                          [(identifier id) (metric-wire value)])))))

(defn wire-result [result]
  (let [timeline-value (:timeline result)]
   (cond-> {:schemaVersion (:schema-version result)
   :valid true
   :model (identifier (:model result))
   :method (identifier (:method result))
   :empirical (boolean (:empirical? result))
   :complete (boolean (:complete? result))
   :engineVersion (:engine-version result)
   :rng {:algorithm (get-in result [:rng :algorithm])
         :library (get-in result [:rng :library])
         :libraryVersion (get-in result [:rng :library-version])
         :seed (get-in result [:rng :seed])
         :derivation (get-in result [:rng :derivation])
         :replicationSeeds (get-in result [:rng :replication-seeds])}
   :duration (:duration result)
   :samplePeriod (:sample-period result)
   :warmUp (:warm-up result)
   :timeline {:startTime (:start-time timeline-value)
              :displayTimeZone (:display-time-zone timeline-value)
              :timeUnit (identifier (:time-unit timeline-value))
              :secondsPerUnit (:seconds-per-unit timeline-value)}
   :eventsProcessed (:events-processed result)
   :summary (scopes-wire (:summary result))
   :series (mapv (fn [bucket]
                   (merge {:start (:start bucket) :end (:end bucket)
                           :startTime (timeline/absolute-time timeline-value (:start bucket))
                           :endTime (timeline/absolute-time timeline-value (:end bucket))}
                          (scopes-wire bucket)))
                 (:series result))
   :warnings (:warnings result)}
     (:stop-reason result) (assoc :stopReason (identifier (:stop-reason result)))
     (contains? result :simulated-until) (assoc :simulatedUntil (:simulated-until result))
     (:engine-work result) (assoc :engineWork (:engine-work result))
     (:precision result) (assoc :precision (:precision result))
     (:replications result) (assoc :replications (:replications result)))))

(defn json-result [result] (json/encode (wire-result result)))
(defn edn-result [result] (pr-str result))

(def ^:private csv-header
  ["model" "seed" "bucket_start" "bucket_end" "bucket_start_time" "bucket_end_time"
   "scope" "id" "class_id" "metric" "value"])

(defn- csv-cell [value]
  (let [text (if (nil? value) "" (str value))]
    (if (re-find #"[\",\r\n]" text)
      (str "\"" (str/replace text "\"" "\"\"") "\"")
      text)))

(defn- csv-row [values] (str/join "," (map csv-cell values)))

(def ^:private class-metrics [:throughput :response-time :queue-length :response-time-sla :sla-met])
(def ^:private node-metrics [:arrival-rate :residence-time :queue-length :utilization :utilization-per-server])

(defn csv-result [result]
  (let [model (identifier (:model result))
        seed (get-in result [:rng :seed])
        timeline-value (:timeline result)
        rows
        (mapcat
         (fn [bucket]
           (concat
            (for [[id metrics] (:classes bucket)
                  metric class-metrics]
              [model seed (:start bucket) (:end bucket)
               (timeline/absolute-time timeline-value (:start bucket))
               (timeline/absolute-time timeline-value (:end bucket))
               "class" (identifier id) ""
               (name metric) (get metrics metric)])
            (mapcat
             (fn [[id metrics]]
               (concat
                (for [metric node-metrics]
                  [model seed (:start bucket) (:end bucket)
                   (timeline/absolute-time timeline-value (:start bucket))
                   (timeline/absolute-time timeline-value (:end bucket))
                   "node" (identifier id) ""
                   (name metric) (get metrics metric)])
                (for [[class-id class-metrics-value] (:classes metrics)
                      metric node-metrics]
                  [model seed (:start bucket) (:end bucket)
                   (timeline/absolute-time timeline-value (:start bucket))
                   (timeline/absolute-time timeline-value (:end bucket))
                   "node-class" (identifier id)
                   (identifier class-id) (name metric) (get class-metrics-value metric)])))
             (:nodes bucket))
            (for [[id metrics] (:tasks bucket)
                  metric node-metrics]
              [model seed (:start bucket) (:end bucket)
               (timeline/absolute-time timeline-value (:start bucket))
               (timeline/absolute-time timeline-value (:end bucket))
               "task" (identifier id) ""
               (name metric) (get metrics metric)])))
         (:series result))]
    (str/join "\n" (cons (csv-row csv-header) (map csv-row rows)))))

(def ^:private palette
  [(Color. 22 106 82) (Color. 37 99 235) (Color. 217 119 6)
   (Color. 190 24 93) (Color. 124 58 237) (Color. 8 145 178)])

(defn- series-for [result scope metric]
  (let [ids (->> (:series result) (mapcat #(keys (get % scope))) distinct vec)]
    (into {}
          (for [id ids]
            [id (mapv (fn [bucket]
                        [(/ (+ (:start bucket) (:end bucket)) 2.0)
                         (get-in bucket [scope id metric])])
                      (:series result))]))))

(defn- draw-panel! [graphics x y width height title series duration]
  (let [left (+ x 58) right (- (+ x width) 18)
        top (+ y 38) bottom (- (+ y height) 36)
        values (keep second (mapcat val series))
        maximum (max 1.0e-12 (double (if (seq values) (apply max values) 1.0)))]
    (.setColor graphics (Color. 255 255 255))
    (.fillRoundRect graphics x y width height 14 14)
    (.setColor graphics (Color. 51 65 85))
    (.setFont graphics (Font. "SansSerif" Font/BOLD 16))
    (.drawString graphics title (+ x 16) (+ y 24))
    (.setColor graphics (Color. 203 213 225))
    (.setStroke graphics (BasicStroke. 1.0))
    (doseq [i (range 5)]
      (let [gy (+ top (* i (/ (- bottom top) 4.0)))]
        (.drawLine graphics left (int gy) right (int gy))))
    (.setColor graphics (Color. 71 85 105))
    (.setFont graphics (Font. "SansSerif" Font/PLAIN 11))
    (.drawString graphics (format "%.3g" maximum) (+ x 8) (+ top 4))
    (.drawString graphics "0" (+ x 35) (+ bottom 4))
    (doseq [[[id points] color index] (map vector series (cycle palette) (range))]
      (.setColor graphics color)
      (.setStroke graphics (BasicStroke. 2.0 BasicStroke/CAP_ROUND BasicStroke/JOIN_ROUND))
      (doseq [[[t0 v0] [t1 v1]] (partition 2 1 (filter #(number? (second %)) points))]
        (let [px0 (+ left (* (/ t0 duration) (- right left)))
              px1 (+ left (* (/ t1 duration) (- right left)))
              py0 (- bottom (* (/ v0 maximum) (- bottom top)))
              py1 (- bottom (* (/ v1 maximum) (- bottom top)))]
          (.drawLine graphics (int px0) (int py0) (int px1) (int py1))))
      (let [legend-x (+ x 16 (* (mod index 5) 128))
            legend-y (+ bottom 18 (* (quot index 5) 14))]
        (.fillOval graphics legend-x (- legend-y 8) 8 8)
      (.setColor graphics (Color. 71 85 105))
        (.drawString graphics (identifier id) (+ legend-x 13) legend-y)))))

(defn- write-png-with-metadata! [image path entries]
  (let [writer (.next (ImageIO/getImageWritersByFormatName "png"))
        params (.getDefaultWriteParam writer)
        metadata (.getDefaultImageMetadata writer
                                           (ImageTypeSpecifier/createFromRenderedImage image)
                                           params)
        root (IIOMetadataNode. "javax_imageio_png_1.0")
        text-node (IIOMetadataNode. "tEXt")]
    (doseq [[key value] entries]
      (let [entry (IIOMetadataNode. "tEXtEntry")]
        (.setAttribute entry "keyword" (str key))
        (.setAttribute entry "value" (str value))
        (.appendChild text-node entry)))
    (.appendChild root text-node)
    (.mergeTree metadata "javax_imageio_png_1.0" root)
    (with-open [output (FileImageOutputStream. (File. (str path)))]
      (.setOutput writer output)
      (.write writer nil (IIOImage. image nil metadata) params))
    (.dispose writer)))

(defn write-png! [result path]
  (let [width 1500 height 1080
        image (BufferedImage. width height BufferedImage/TYPE_INT_ARGB)
        graphics (.createGraphics image)
        panels [[:classes :throughput "Class throughput"]
                [:classes :response-time "Class response time"]
                [:classes :queue-length "Class queue length"]
                [:nodes :utilization-per-server "Resource utilization / server"]
                [:nodes :queue-length "Resource queue length"]
                [:nodes :residence-time "Resource residence time"]]]
    (try
      (.setRenderingHint graphics RenderingHints/KEY_ANTIALIASING RenderingHints/VALUE_ANTIALIAS_ON)
      (.setColor graphics (Color. 241 245 249))
      (.fillRect graphics 0 0 width height)
      (.setColor graphics (Color. 15 23 42))
      (.setFont graphics (Font. "SansSerif" Font/BOLD 25))
      (.drawString graphics (str (identifier (:model result)) " - simulation") 32 36)
      (.setFont graphics (Font. "SansSerif" Font/PLAIN 13))
      (.setColor graphics (Color. 71 85 105))
      (.drawString graphics
                   (str "seed " (get-in result [:rng :seed]) " - duration " (:duration result)
                        " - bucket " (:sample-period result)) 32 59)
      (when-let [start (get-in result [:timeline :start-time])]
        (.drawString graphics
                     (str "starts " start " (" (get-in result [:timeline :display-time-zone]) ")")
                     820 59))
      (doseq [[index [scope metric title]] (map-indexed vector panels)]
        (let [column (mod index 2) row (quot index 2)]
          (draw-panel! graphics (+ 24 (* column 738)) (+ 78 (* row 330)) 714 306
                       title (series-for result scope metric) (:duration result))))
      (write-png-with-metadata!
       image path
       {"model" (identifier (:model result))
        "seed" (get-in result [:rng :seed])
        "engine" (:engine-version result)
        "start-time" (or (get-in result [:timeline :start-time]) "relative")
        "display-time-zone" (or (get-in result [:timeline :display-time-zone]) "relative")
        "time-unit" (name (get-in result [:timeline :time-unit] :seconds))
        "duration" (:duration result)
        "sample-period" (:sample-period result)})
      (finally (.dispose graphics)))))
