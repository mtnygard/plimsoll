(ns cljpdq.json
  "Small dependency-free deterministic JSON encoder for machine output."
  (:require [clojure.string :as str]))

(defn- key-string [value]
  (cond
    (keyword? value) (if-let [ns (namespace value)]
                       (str ns "/" (name value))
                       (name value))
    (symbol? value) (str value)
    :else (str value)))

(defn- escape-string [value]
  (str/escape (str value)
              {\" "\\\""
               \\ "\\\\"
               \backspace "\\b"
               \formfeed "\\f"
               \newline "\\n"
               \return "\\r"
               \tab "\\t"}))

(declare encode)

(defn- encode-map [value]
  (let [entries (sort-by (comp key-string key) value)]
    (str "{"
         (str/join ","
                   (map (fn [[k v]]
                          (str (encode (key-string k)) ":" (encode v)))
                        entries))
         "}")))

(defn encode
  "Encode a Clojure value as compact JSON with deterministically sorted keys."
  [value]
  (cond
    (nil? value) "null"
    (string? value) (str "\"" (escape-string value) "\"")
    (keyword? value) (encode (name value))
    (symbol? value) (encode (str value))
    (boolean? value) (str value)
    (number? value) (if (Double/isFinite (double value)) (str value) "null")
    (map? value) (encode-map value)
    (set? value) (str "[" (str/join "," (map encode (sort-by key-string value))) "]")
    (sequential? value) (str "[" (str/join "," (map encode value)) "]")
    :else (encode (str value))))

