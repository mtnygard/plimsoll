(ns web-app
  (:require [plimsoll.core :as p]))

(def web-app
  (p/model
   :web-app
   [(p/resource :cpu)
    (p/resource :disk)
    (p/resource :network {:kind :delay})]
   [(p/open-class :requests
                    35.0
                    {:cpu {:visits 2.0 :service-time 0.004}
                     :disk {:visits 0.4 :service-time 0.012}
                     :network 0.002})]))

(defn -main []
  (println (p/report (p/solve web-app))))
