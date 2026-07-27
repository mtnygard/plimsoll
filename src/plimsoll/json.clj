(ns plimsoll.json
  "Small dependency-free deterministic JSON codec for machine interchange."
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

(defn- json-error [message index]
  (throw (ex-info message {:code :invalid-json :index index})))

(defn decode
  "Decode one JSON value. Object keys remain strings. Rejects trailing input."
  [input]
  (let [source (str input)
        length (count source)
        cursor (volatile! 0)]
    (letfn [(peek-char []
              (when (< @cursor length) (.charAt source @cursor)))
            (take-char []
              (let [ch (peek-char)]
                (when ch (vswap! cursor inc))
                ch))
            (skip-space []
              (while (and (peek-char)
                          (Character/isWhitespace ^char (peek-char)))
                (vswap! cursor inc)))
            (read-hex []
              (let [start @cursor
                    end (+ start 4)]
                (when (> end length)
                  (json-error "Incomplete JSON unicode escape" start))
                (let [digits (subs source start end)]
                  (when-not (re-matches #"[0-9a-fA-F]{4}" digits)
                    (json-error "Invalid JSON unicode escape" start))
                  (vreset! cursor end)
                  (char (Integer/parseInt digits 16)))))
            (read-string-value []
              (when-not (= \" (take-char))
                (json-error "Expected JSON string" @cursor))
              (let [builder (StringBuilder.)]
                (loop []
                  (let [ch (take-char)]
                    (cond
                      (nil? ch) (json-error "Unterminated JSON string" @cursor)
                      (= ch \") (str builder)
                      (= ch \\)
                      (let [escaped (take-char)]
                        (case escaped
                          \" (.append builder \")
                          \\ (.append builder \\)
                          \/ (.append builder \/)
                          \b (.append builder \backspace)
                          \f (.append builder \formfeed)
                          \n (.append builder \newline)
                          \r (.append builder \return)
                          \t (.append builder \tab)
                          \u (.append builder (read-hex))
                          (json-error "Invalid JSON string escape" @cursor))
                        (recur))
                      (< (int ch) 0x20)
                      (json-error "Control character in JSON string" @cursor)
                      :else (do (.append builder ch) (recur)))))))
            (read-number []
              (let [start @cursor]
                (when (= \- (peek-char)) (vswap! cursor inc))
                (if (= \0 (peek-char))
                  (vswap! cursor inc)
                  (do
                    (when-not (and (peek-char) (Character/isDigit ^char (peek-char)))
                      (json-error "Invalid JSON number" @cursor))
                    (while (and (peek-char) (Character/isDigit ^char (peek-char)))
                      (vswap! cursor inc))))
                (when (= \. (peek-char))
                  (vswap! cursor inc)
                  (when-not (and (peek-char) (Character/isDigit ^char (peek-char)))
                    (json-error "Invalid JSON number fraction" @cursor))
                  (while (and (peek-char) (Character/isDigit ^char (peek-char)))
                    (vswap! cursor inc)))
                (when (#{\e \E} (peek-char))
                  (vswap! cursor inc)
                  (when (#{\+ \-} (peek-char)) (vswap! cursor inc))
                  (when-not (and (peek-char) (Character/isDigit ^char (peek-char)))
                    (json-error "Invalid JSON exponent" @cursor))
                  (while (and (peek-char) (Character/isDigit ^char (peek-char)))
                    (vswap! cursor inc)))
                (let [token (subs source start @cursor)]
                  (try
                    (if (re-find #"[.eE]" token)
                      (let [number (Double/parseDouble token)]
                        (when-not (Double/isFinite number)
                          (json-error "JSON number is outside the finite range"
                                      start))
                        number)
                      (Long/parseLong token))
                    (catch NumberFormatException _
                      (try
                        (bigdec token)
                        (catch Exception _
                          (json-error "Invalid JSON number" start))))))))
            (expect-literal [literal value]
              (let [end (+ @cursor (count literal))]
                (when (or (> end length)
                          (not= literal (subs source @cursor end)))
                  (json-error (str "Expected " literal) @cursor))
                (vreset! cursor end)
                value))
            (read-array []
              (take-char)
              (skip-space)
              (if (= \] (peek-char))
                (do (take-char) [])
                (loop [values []]
                  (let [value (read-value)]
                    (skip-space)
                    (case (take-char)
                      \] (conj values value)
                      \, (do (skip-space) (recur (conj values value)))
                      (json-error "Expected ',' or ']' in JSON array" @cursor))))))
            (read-object []
              (take-char)
              (skip-space)
              (if (= \} (peek-char))
                (do (take-char) {})
                (loop [value {}]
                  (when-not (= \" (peek-char))
                    (json-error "Expected string key in JSON object" @cursor))
                  (let [key (read-string-value)]
                    (skip-space)
                    (when-not (= \: (take-char))
                      (json-error "Expected ':' after JSON object key" @cursor))
                    (skip-space)
                    (let [entry-value (read-value)]
                      (skip-space)
                      (case (take-char)
                        \} (assoc value key entry-value)
                        \, (do (skip-space) (recur (assoc value key entry-value)))
                        (json-error "Expected ',' or '}' in JSON object" @cursor)))))))
            (read-value []
              (skip-space)
              (case (peek-char)
                nil (json-error "Expected JSON value" @cursor)
                \" (read-string-value)
                \{ (read-object)
                \[ (read-array)
                \t (expect-literal "true" true)
                \f (expect-literal "false" false)
                \n (expect-literal "null" nil)
                (if (or (= \- (peek-char))
                        (Character/isDigit ^char (peek-char)))
                  (read-number)
                  (json-error "Unexpected character in JSON" @cursor))))]
      (let [value (read-value)]
        (skip-space)
        (when (< @cursor length)
          (json-error "Trailing content after JSON value" @cursor))
        value))))
