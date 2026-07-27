(ns plimsoll.study-web-test
  (:require [plimsoll.gui :as gui]
            [plimsoll.study :as study]
            [plimsoll.study-test :refer [with-temp-study]]
            [plimsoll.study-web :as study-web]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]])
  (:import [java.net URI]
           [java.net.http HttpClient HttpRequest
            HttpResponse$BodyHandlers]))

(deftest study-api-is-readable-but-writes-require-local-token
  (with-temp-study
    (fn [root]
      (study/init-study! root "web" nil)
      (is (= 200 (:status (study-web/handle
                           root "secret"
                           {:method :get :path "/api/study"
                            :headers {} :body nil}))))
      (is (= 403 (:status (study-web/handle
                           root "secret"
                           {:method :post :path "/api/study/reviews"
                            :headers {} :body "{}"}))))
      (is (= 403 (:status (study-web/handle
                           root "secret"
                           {:method :post :path "/api/study/reviews"
                            :headers {"x-plimsoll-study-token" "secret"
                                      "origin" "https://attacker.example"}
                            :body "{}"})))))))

(deftest study-server-serves-the-dedicated-tokenized-review-page
  (with-temp-study
    (fn [root]
      (study/init-study! root "browser-study" nil)
      (let [{:keys [url token stop]} (gui/start-study! root {:port 0})
            client (HttpClient/newHttpClient)]
        (try
          (let [page (.send client
                            (-> (HttpRequest/newBuilder (URI/create url))
                                (.GET) (.build))
                            (HttpResponse$BodyHandlers/ofString))
                status (.send client
                              (-> (HttpRequest/newBuilder
                                   (URI/create (str url "/api/study")))
                                  (.GET) (.build))
                              (HttpResponse$BodyHandlers/ofString))]
            (is (= 200 (.statusCode page)))
            (is (str/includes? (.body page) token))
            (is (str/includes? (.body page) "Model discovery"))
            (is (= 200 (.statusCode status)))
            (is (str/includes? (.body status) "browser-study")))
          (finally (stop)))))))
