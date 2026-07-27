(ns plimsoll.study-web
  "Pure request routing for the local study browser API."
  (:require [plimsoll.discovery :as discovery]
            [plimsoll.json :as json]
            [plimsoll.study :as study]
            [clojure.string :as str]))

(defn- keywordize [value]
  (cond
    (map? value) (into {} (for [[key entry] value]
                            [(if (string? key) (keyword key) key)
                             (keywordize entry)]))
    (vector? value) (mapv keywordize value)
    :else value))

(defn- local-origin? [origin]
  (or (str/blank? origin)
      (boolean
       (re-matches #"https?://(127(?:\.\d{1,3}){3}|localhost|\[::1\])(?::\d+)?"
                   origin))))

(defn- authorized? [request token]
  (= token (or (get-in request [:headers "x-plimsoll-study-token"])
               (get-in request [:headers "X-Plimsoll-Study-Token"]))))

(defn- response [status body]
  {:status status :content-type "application/json; charset=utf-8" :body body})

(defn handle
  "Handle a data-only request map and return a data-only response map."
  [root token {:keys [method path headers body] :as request}]
  (try
    (let [method (keyword (str/lower-case (name method)))
          mutating? (#{:post :put :delete :patch} method)
          origin (or (get headers "origin") (get headers "Origin"))]
      (cond
        (and mutating? (not (local-origin? origin)))
        (response 403 {:error "Cross-origin study writes are forbidden"})

        (and mutating? (not (authorized? request token)))
        (response 403 {:error "Missing or invalid study token"})

        (and (= :get method) (= path "/api/study"))
        (response 200
                  (assoc (study/status root)
                         :manifest (study/read-manifest root)))

        (and (= :get method) (= path "/api/study/discovery"))
        (response 200 (discovery/review-view root))

        (and (= :post method) (= path "/api/study/reviews"))
        (let [input (keywordize (json/decode (or body "{}")))]
          (response 200
                    (discovery/save-review! root (:expectedRevision input)
                                            (:decisions input))))

        (and (= :post method) (= path "/api/study/baselines"))
        (let [input (keywordize (json/decode (or body "{}")))]
          (response 200
                    (discovery/accept-baseline!
                     root (:expectedRevision input))))

        (and (= :get method) (str/starts-with? path "/api/study/runs/"))
        (let [id (subs path (count "/api/study/runs/"))]
          (response 200 (study/read-artifact root :run id)))

        :else
        (response 404 {:error "Not found"})))
    (catch Exception error
      (let [code (or (:code (ex-data error)) :study-request-failed)
            status (case code
                     (:revision-conflict :not-ready) 409
                     (:artifact-not-found :discovery-not-found) 404
                     (:invalid-review :invalid-artifact
                      :invalid-baseline :invalid-json) 400
                     500)]
        (response status
                  (cond-> {:error (.getMessage error) :code code}
                    (:blocking (ex-data error))
                    (assoc :blocking (:blocking (ex-data error)))
                    (:errors (ex-data error))
                    (assoc :details (:errors (ex-data error)))))))))
