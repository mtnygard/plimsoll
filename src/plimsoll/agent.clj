(ns plimsoll.agent
  "Provider-neutral, redacted model-completion request and proposal exchange."
  (:require [plimsoll.discovery :as discovery]
            [plimsoll.study :as study]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.string :as str]))

(def schema-version 1)

(defn- write-edn! [path value]
  (with-open [writer (io/writer path :encoding "UTF-8")]
    (binding [*out* writer
              pprint/*print-right-margin* 100]
      (pprint/pprint value))))

(defn- read-one-edn [path]
  (with-open [reader (java.io.PushbackReader. (io/reader path))]
    (let [value (edn/read {:eof ::eof} reader)
          trailing (edn/read {:eof ::eof} reader)]
      (when (= value ::eof)
        (throw (ex-info "Agent proposal file is empty"
                        {:code :empty-agent-proposals})))
      (when-not (= trailing ::eof)
        (throw (ex-info "Agent proposal file must contain one EDN value"
                        {:code :multiple-edn-values})))
      value)))

(defn- redacted-observation [observation]
  (select-keys observation
               [:target :state :value :unit :method :coverage
                :limitations :evidence-refs]))

(defn export-request!
  [root output]
  (let [manifest (study/read-manifest root)
        discovery-descriptor (study/active-artifact root :discovery)
        evidence-descriptor (study/active-artifact root :evidence)]
    (when-not (and discovery-descriptor evidence-descriptor)
      (throw (ex-info "Discovery and evidence are required before agent export"
                      {:code :discovery-not-found})))
    (let [discovery-data (study/read-artifact root discovery-descriptor)
          evidence-data (study/read-artifact root evidence-descriptor)
          request
          {:plimsoll.agent/request-schema-version schema-version
           :study (:id manifest)
           :discovery (:id discovery-descriptor)
           :purpose :model-completion-proposals
           :gaps (:blocking (discovery/readiness
                             discovery-data
                             (when-let [assumptions
                                        (study/active-artifact root :assumptions)]
                               (study/read-artifact root assumptions))))
           :sensitivity
           (when-let [assumptions
                      (study/active-artifact root :assumptions)]
             (discovery/sensitivity-results
              (:id manifest) discovery-data
              (study/read-artifact root assumptions)))
           :evidence (mapv redacted-observation (:observations evidence-data))
           :constraints
           {:do-not-change-measured-evidence true
            :do-not-use-latency-as-service-demand true
            :open-workloads-only true
            :analyst-acceptance-required true
            :no-raw-telemetry-included true}
           :proposal-contract
           {:required [:target :evidence-refs :rationale
                       :limitations :likely-impact]
            :one-of [:value :range :alternatives]
            :target {:entity :keyword :id :string :field :keyword
                     :resource :optional-string}}}
          descriptor (study/save-edn-artifact!
                      root :agent-request request
                      [(:id discovery-descriptor) (:id evidence-descriptor)])
          persisted (study/read-artifact root descriptor)]
      (write-edn! output persisted)
      {:schemaVersion schema-version
       :valid true
       :request (:id descriptor)
       :output (.getAbsolutePath (io/file output))
       :rawTelemetryIncluded false
       :revision (:revision (study/read-manifest root))})))

(defn- proposal-errors [proposals measured-targets]
  (vec
   (mapcat
    (fn [[index proposal]]
      (let [target (discovery/semantic-target (:target proposal))]
        (concat
         (when (contains? measured-targets target)
           [(study/issue [:proposals index :target] :measured-evidence-target
                         "Agent proposals cannot replace measured evidence")])
         (when-not (or (contains? proposal :value)
                       (contains? proposal :range)
                       (seq (:alternatives proposal)))
           [(study/issue [:proposals index] :missing-proposal-value
                         "Proposal requires a value, range, or alternatives")])
         (when-not (vector? (:evidence-refs proposal))
           [(study/issue [:proposals index :evidence-refs]
                         :missing-evidence-references
                         "Proposal requires an evidence-refs vector")])
         (when (str/blank? (str (or (:rationale proposal) "")))
           [(study/issue [:proposals index :rationale] :missing-rationale
                         "Proposal rationale is required")])
         (when (str/blank? (str (or (:limitations proposal) "")))
           [(study/issue [:proposals index :limitations] :missing-limitations
                         "Proposal limitations are required")])
         (when (str/blank? (str (or (:likely-impact proposal) "")))
           [(study/issue [:proposals index :likely-impact] :missing-impact
                         "Proposal likely impact is required")]))))
    (map-indexed vector proposals))))

(defn import-proposals!
  [root input]
  (let [value (read-one-edn input)
        proposals (vec (:proposals value))
        evidence-descriptor (study/active-artifact root :evidence)
        discovery-descriptor (study/active-artifact root :discovery)]
    (when-not (= schema-version (:plimsoll.agent/proposal-schema-version value))
      (throw (ex-info "Agent proposal schema version must be 1"
                      {:code :unsupported-agent-proposal-schema})))
    (when-not (vector? (:proposals value))
      (throw (ex-info "Agent proposal artifact requires a :proposals vector"
                      {:code :invalid-agent-proposals})))
    (let [evidence (when evidence-descriptor
                     (study/read-artifact root evidence-descriptor))
          measured-targets
          (set (for [observation (:observations evidence)
                     :when (= :measured (:state observation))]
                 (discovery/semantic-target (:target observation))))
          errors (proposal-errors proposals measured-targets)]
      (when (seq errors)
        (throw (ex-info "Agent proposals failed validation"
                        {:code :invalid-agent-proposals :errors errors})))
      (let [normalized
            {:plimsoll.agent/proposal-schema-version schema-version
             :provider (:provider value)
             :model (:model value)
             :request (:request value)
             :proposals
             (mapv (fn [proposal]
                     (-> proposal
                         (update :target discovery/semantic-target)
                         (assoc :disposition :unresolved)))
                   proposals)}
            descriptor
            (study/save-edn-artifact!
             root :agent-proposals normalized
             (vec (remove nil? [(:id discovery-descriptor)
                                (:id evidence-descriptor)])))]
        {:schemaVersion schema-version
         :valid true
         :proposals (:id descriptor)
         :proposalCount (count proposals)
         :revision (:revision (study/read-manifest root))}))))
