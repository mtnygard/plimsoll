(ns web-app
  (:require [cljpdq.core :as pdq]))

(def web-app
  (pdq/model
   :web-app
   [(pdq/resource :cpu)
    (pdq/resource :disk)
    (pdq/resource :network {:kind :delay})]
   [(pdq/open-class :requests
                    35.0
                    {:cpu {:visits 2.0 :service-time 0.004}
                     :disk {:visits 0.4 :service-time 0.012}
                     :network 0.002})]))

(defn -main []
  (println (pdq/report (pdq/solve web-app))))
