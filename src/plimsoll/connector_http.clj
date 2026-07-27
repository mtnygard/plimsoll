(ns plimsoll.connector-http
  "Injectable JDK HTTP transport used by read-only observability connectors."
  (:require [clojure.string :as str])
  (:import [java.net URI URLEncoder]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers
            HttpResponse$BodyHandlers]
           [java.nio.charset StandardCharsets]
           [java.time Duration]))

(defn url-encode [value]
  (URLEncoder/encode (str value) StandardCharsets/UTF_8))

(defn query-string [parameters]
  (str/join "&"
            (for [[key value] parameters
                  :when (some? value)]
              (str (url-encode (name key)) "=" (url-encode value)))))

(defn default-send
  [{:keys [method url headers body timeout-seconds]
    :or {method :get timeout-seconds 30}}]
  (let [builder (HttpRequest/newBuilder (URI/create url))
        builder (.timeout builder (Duration/ofSeconds timeout-seconds))
        builder (reduce (fn [request [key value]]
                          (.header request (name key) (str value)))
                        builder headers)
        publisher (if (some? body)
                    (HttpRequest$BodyPublishers/ofString (str body))
                    (HttpRequest$BodyPublishers/noBody))
        request (case method
                  :get (.GET builder)
                  :post (.POST builder publisher)
                  (.method builder (str/upper-case (name method)) publisher))
        response (.send (HttpClient/newHttpClient)
                        (.build request)
                        (HttpResponse$BodyHandlers/ofString))]
    {:status (.statusCode response)
     :headers (into {}
                    (for [[key values] (.map (.headers response))]
                      [(str/lower-case key) (vec values)]))
     :body (.body response)}))

(def ^:dynamic *send* default-send)

(defn request!
  "Send a request with bounded retries for 429 and 5xx responses."
  ([request] (request! request 3))
  ([request max-attempts]
   (loop [attempt 1]
     (let [response (*send* request)
           retry? (or (= 429 (:status response))
                      (<= 500 (:status response) 599))]
       (if (and retry? (< attempt max-attempts))
         (let [retry-after (some-> response :headers (get "retry-after") first
                                   parse-long)
               delay-ms (min 2000 (* 1000 (or retry-after attempt)))]
           (Thread/sleep delay-ms)
           (recur (inc attempt)))
         response)))))

(defn successful! [response operation]
  (when-not (<= 200 (:status response) 299)
    (throw (ex-info (str operation " failed with HTTP " (:status response))
                    {:code :connector-http-error
                     :status (:status response)
                     :operation operation})))
  response)
