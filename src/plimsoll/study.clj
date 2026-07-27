(ns plimsoll.study
  "Versioned, local study persistence and artifact validation."
  (:require [plimsoll.model :as model]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.string :as str])
  (:import [java.io ByteArrayInputStream FileInputStream PushbackReader]
           [java.nio.charset StandardCharsets]
           [java.nio.file AtomicMoveNotSupportedException Files LinkOption OpenOption
            Path StandardCopyOption]
           [java.security MessageDigest]
           [java.time Instant]))

(def schema-version 1)

(def ^:private artifact-locations
  {:evidence ["evidence" "evidence"]
   :discovery ["discovery" "discovery"]
   :assumptions ["assumptions" "assumptions"]
   :agent-request ["assumptions" "agent-request"]
   :agent-proposals ["assumptions" "agent-proposals"]
   :model ["models" "baseline"]
   :run ["runs" "run"]})

(def study-directories
  ["imports" "evidence" "discovery" "assumptions" "models"
   "scenarios" "runs" "reports"])

(defn now [] (str (Instant/now)))

(defn issue
  ([path code message] (issue path code message nil))
  ([path code message details]
   (cond-> {:path (vec path) :code code :message message}
     details (assoc :details details))))

(defn root-path ^Path [root]
  (let [path (cond
               (instance? Path root) root
               (instance? java.io.File root) (.toPath ^java.io.File root)
               :else (.toPath (io/file root)))]
    (.normalize (.toAbsolutePath ^Path path))))

(defn resolve-path
  "Resolve a study-relative path and reject traversal outside the study."
  ^Path [root relative]
  (let [root (root-path root)
        relative-path (.normalize (.resolve root (str relative)))]
    (when-not (.startsWith relative-path root)
      (throw (ex-info "Artifact path escapes the study"
                      {:code :path-outside-study :path (str relative)})))
    (when (Files/exists root (make-array LinkOption 0))
      (let [root-real (.toRealPath root (make-array LinkOption 0))
            existing
            (loop [candidate relative-path]
              (cond
                (nil? candidate) nil
                (Files/exists candidate (make-array LinkOption 0)) candidate
                :else (recur (.getParent candidate))))]
        (when (and existing
                   (not (.startsWith
                         (.toRealPath existing (make-array LinkOption 0))
                         root-real)))
          (throw (ex-info "Artifact path resolves outside the study"
                          {:code :path-outside-study
                           :path (str relative)})))))
    relative-path))

(defn- manifest-path ^Path [root]
  (resolve-path root "study.edn"))

(defn- read-one-edn [path]
  (with-open [reader (PushbackReader. (io/reader (.toFile ^Path path)))]
    (let [value (edn/read {:eof ::eof} reader)
          trailing (edn/read {:eof ::eof} reader)]
      (when (= value ::eof)
        (throw (ex-info (str path " is empty") {:code :empty-artifact})))
      (when-not (= trailing ::eof)
        (throw (ex-info (str path " contains multiple EDN values")
                        {:code :multiple-edn-values})))
      value)))

(defn read-manifest [root]
  (let [path (manifest-path root)]
    (when-not (Files/isRegularFile path (make-array LinkOption 0))
      (throw (ex-info (str "Study manifest not found: " path)
                      {:code :study-not-found :path (str path)})))
    (read-one-edn path)))

(defn- write-edn! [^Path path value]
  (with-open [writer (io/writer (.toFile path) :encoding "UTF-8")]
    (binding [*out* writer
              pprint/*print-right-margin* 100]
      (pprint/pprint value))))

(defn- atomic-write-edn! [^Path path value]
  (let [parent (.getParent path)
        temporary (Files/createTempFile parent ".plimsoll-" ".tmp"
                                        (make-array java.nio.file.attribute.FileAttribute 0))]
    (try
      (write-edn! temporary value)
      (try
        (Files/move temporary path
                    (into-array StandardCopyOption
                                [StandardCopyOption/ATOMIC_MOVE
                                 StandardCopyOption/REPLACE_EXISTING]))
        (catch AtomicMoveNotSupportedException _
          (Files/move temporary path
                      (into-array StandardCopyOption
                                  [StandardCopyOption/REPLACE_EXISTING]))))
      (finally
        (Files/deleteIfExists temporary)))))

(defn manifest-errors [manifest]
  (vec
   (concat
    (when-not (map? manifest)
      [(issue [] :invalid-manifest "Study manifest must be an EDN map")])
    (when-not (= schema-version (:plimsoll.study/schema-version manifest))
      [(issue [:plimsoll.study/schema-version] :unsupported-study-schema
              "Study schema version must be 1")])
    (when-not (and (string? (:id manifest)) (not (str/blank? (:id manifest))))
      [(issue [:id] :invalid-study-id "Study :id must be a non-blank string")])
    (when-not (nat-int? (:revision manifest))
      [(issue [:revision] :invalid-revision "Study :revision must be a non-negative integer")])
    (when-not (vector? (:artifacts manifest))
      [(issue [:artifacts] :invalid-artifacts "Study :artifacts must be a vector")])
    (when-not (map? (:active manifest))
      [(issue [:active] :invalid-active-artifacts "Study :active must be a map")]))))

(defn init-study!
  "Create a new study and its artifact directories without overwriting a study."
  [root id title]
  (let [root (root-path root)
        manifest-file (manifest-path root)]
    (when (Files/exists manifest-file (make-array LinkOption 0))
      (throw (ex-info (str "Study already exists: " root)
                      {:code :study-exists :path (str root)})))
    (when (str/blank? (str id))
      (throw (ex-info "Study id must not be blank" {:code :invalid-study-id})))
    (Files/createDirectories root (make-array java.nio.file.attribute.FileAttribute 0))
    (doseq [directory study-directories]
      (Files/createDirectories (resolve-path root directory)
                               (make-array java.nio.file.attribute.FileAttribute 0)))
    (let [manifest (cond-> {:plimsoll.study/schema-version schema-version
                            :id (str id)
                            :created-at (now)
                            :revision 0
                            :artifacts []
                            :active {}}
                     (not (str/blank? (str title))) (assoc :title (str title)))]
      (atomic-write-edn! manifest-file manifest)
      manifest)))

(defn- digest-stream [stream]
  (let [digest (MessageDigest/getInstance "SHA-256")
        buffer (byte-array 65536)]
    (loop []
      (let [read (.read stream buffer)]
        (when (pos? read)
          (.update digest buffer 0 read)
          (recur))))
    (apply str (map #(format "%02x" (bit-and 0xff %)) (.digest digest)))))

(defn sha256-file [path]
  (with-open [stream (FileInputStream. (.toFile ^Path path))]
    (digest-stream stream)))

(defn sha256-bytes [bytes]
  (with-open [stream (ByteArrayInputStream. bytes)]
    (digest-stream stream)))

(defn- extension [filename]
  (let [name (.getName (io/file filename))
        index (.lastIndexOf name ".")]
    (if (and (pos? index) (< index (dec (count name))))
      (let [suffix (subs name index)]
        (if (re-matches #"\.[A-Za-z0-9._-]{1,20}" suffix) suffix ""))
      "")))

(defn- next-artifact-id [manifest type]
  (let [[_ prefix] (or (get artifact-locations type)
                       (when (= type :import) ["imports" "import"]))
        number (inc (count (filter #(= type (:type %)) (:artifacts manifest))))]
    (format "%s-%03d" prefix number)))

(defn- update-manifest!
  [root expected-revision f]
  (let [manifest (read-manifest root)]
    (when (and (some? expected-revision)
               (not= expected-revision (:revision manifest)))
      (throw (ex-info "Study changed since it was loaded"
                      {:code :revision-conflict
                       :expected expected-revision
                       :actual (:revision manifest)})))
    (let [updated (-> (f manifest)
                      (assoc :revision (inc (:revision manifest))
                             :updated-at (now)))]
      (let [errors (manifest-errors updated)]
        (when (seq errors)
          (throw (ex-info "Refusing to write invalid study manifest"
                          {:code :invalid-manifest :errors errors}))))
      (atomic-write-edn! (manifest-path root) updated)
      updated)))

(defn- register-artifact!
  [root descriptor expected-revision active-key]
  (update-manifest!
   root expected-revision
   (fn [manifest]
     (cond-> (update manifest :artifacts conj descriptor)
       active-key (assoc-in [:active active-key] (:id descriptor))))))

(defn artifact-by-id [manifest artifact-id]
  (some #(when (= artifact-id (:id %)) %) (:artifacts manifest)))

(defn active-artifact [root type]
  (let [manifest (read-manifest root)
        id (get-in manifest [:active type])]
    (when id (artifact-by-id manifest id))))

(defn read-artifact
  ([root descriptor]
   (let [path (resolve-path root (:path descriptor))]
     (when-not (Files/isRegularFile path (make-array LinkOption 0))
       (throw (ex-info (str "Artifact file not found: " (:path descriptor))
                       {:code :artifact-not-found :artifact (:id descriptor)})))
     (read-one-edn path)))
  ([root type artifact-id]
   (let [manifest (read-manifest root)
         descriptor (artifact-by-id manifest artifact-id)]
     (when-not (and descriptor (= type (:type descriptor)))
       (throw (ex-info (str "Artifact not found: " artifact-id)
                       {:code :artifact-not-found :artifact artifact-id})))
     (read-artifact root descriptor))))

(defn preserve-import!
  "Copy one source file unchanged into imports and register its checksum."
  [root source role metadata]
  (let [root (root-path root)
        source-path (.normalize (.toAbsolutePath (.toPath (io/file source))))]
    (when-not (Files/isRegularFile source-path (make-array LinkOption 0))
      (throw (ex-info (str "Import file not found: " source)
                      {:code :import-not-found :path (str source)})))
    (let [sha (sha256-file source-path)
          manifest (read-manifest root)
          existing (some #(when (and (= :import (:type %))
                                     (= sha (:sha256 %))
                                     (= role (get-in % [:source :role])))
                            %)
                         (:artifacts manifest))]
      (if existing
        existing
        (let [relative (str "imports/" sha (extension (str source-path)))
              target (resolve-path root relative)]
          (when-not (Files/exists target (make-array LinkOption 0))
            (Files/copy source-path target (make-array StandardCopyOption 0)))
          (let [descriptor {:id (next-artifact-id manifest :import)
                            :type :import
                            :path relative
                            :sha256 sha
                            :bytes (Files/size target)
                            :created-at (now)
                            :parents []
                            :source (merge {:role role
                                            :original-name (.getName (io/file source))}
                                           metadata)}]
            (register-artifact! root descriptor nil nil)
            descriptor))))))

(defn preserve-import-bytes!
  "Persist an immutable connector response without exposing credentials."
  [root bytes extension role metadata]
  (let [bytes (if (string? bytes)
                (.getBytes ^String bytes StandardCharsets/UTF_8)
                bytes)
        sha (sha256-bytes bytes)
        suffix (if (re-matches #"\.[A-Za-z0-9._-]{1,20}" (str extension))
                 (str extension) "")
        manifest (read-manifest root)
        existing (some #(when (and (= :import (:type %))
                                   (= sha (:sha256 %))
                                   (= role (get-in % [:source :role])))
                          %)
                       (:artifacts manifest))]
    (if existing
      existing
      (let [relative (str "imports/" sha suffix)
            target (resolve-path root relative)]
        (when-not (Files/exists target (make-array LinkOption 0))
          (Files/write target bytes (make-array OpenOption 0)))
        (let [descriptor {:id (next-artifact-id manifest :import)
                          :type :import
                          :path relative
                          :sha256 sha
                          :bytes (alength ^bytes bytes)
                          :created-at (now)
                          :parents []
                          :source (merge {:role role} metadata)}]
          (register-artifact! root descriptor nil nil)
          descriptor)))))

(defn- artifact-data-errors [type data]
  (let [observations (or (:observations data) (:evidence data))
        decisions (:decisions data)
        proposals (:proposals data)]
    (vec
     (concat
      (when-not (map? data)
        [(issue [] :invalid-artifact "Artifact content must be an EDN map")])
      (when (and (= type :evidence) (not (vector? observations)))
        [(issue [:observations] :invalid-observations
                "Evidence must contain an observations vector")])
      (when (= type :evidence)
        (mapcat
         (fn [[index observation]]
           (concat
            (when-not (map? (:target observation))
              [(issue [:observations index :target] :invalid-target
                      "Evidence target must be a semantic map")])
            (when-not (#{:measured :derived :assumed :missing} (:state observation))
              [(issue [:observations index :state] :invalid-evidence-state
                      "Evidence state must be measured, derived, assumed, or missing")])))
         (map-indexed vector observations)))
      (when (and (= type :discovery)
                 (not (and (vector? (:resources data))
                           (vector? (:workloads data))
                           (vector? (:unresolved data)))))
        [(issue [] :invalid-discovery
                "Discovery requires resources, workloads, and unresolved vectors")])
      (when (and (= type :assumptions) (not (vector? decisions)))
        [(issue [:decisions] :invalid-decisions
                "Assumptions must contain a decisions vector")])
      (when (= type :assumptions)
        (mapcat
         (fn [[index decision]]
           (concat
            (when-not (map? (:target decision))
              [(issue [:decisions index :target] :invalid-target
                      "Decision target must be a semantic map")])
            (when-not (#{:accepted :edited :rejected :unresolved}
                       (:disposition decision))
              [(issue [:decisions index :disposition] :invalid-disposition
                      "Decision disposition is invalid")])))
         (map-indexed vector decisions)))
      (when (and (= type :agent-proposals) (not (vector? proposals)))
        [(issue [:proposals] :invalid-proposals
                "Agent proposals must contain a proposals vector")])
      (when (= type :agent-proposals)
        (mapcat
         (fn [[index proposal]]
           (concat
            (when-not (map? (:target proposal))
              [(issue [:proposals index :target] :invalid-target
                      "Proposal target must be semantic")])
            (when-not (or (contains? proposal :value)
                          (contains? proposal :range)
                          (seq (:alternatives proposal)))
              [(issue [:proposals index] :missing-proposal
                      "Proposal requires a value, range, or alternatives")])
            (when (str/blank? (str (:rationale proposal)))
              [(issue [:proposals index :rationale] :missing-rationale
                      "Proposal rationale is required")])))
         (map-indexed vector proposals)))
      (when (and (= type :run)
                 (not (and (string? (:model-sha256 data))
                           (map? (:result data)))))
        [(issue [] :invalid-run "Run requires model-sha256 and result")])))))

(defn save-edn-artifact!
  "Write an immutable EDN artifact and register it as the active revision."
  ([root type data parents] (save-edn-artifact! root type data parents nil))
  ([root type data parents expected-revision]
   (let [[directory prefix] (get artifact-locations type)]
     (when-not directory
       (throw (ex-info (str "Unsupported artifact type: " type)
                       {:code :unsupported-artifact-type :type type})))
     (let [errors (artifact-data-errors type data)]
       (when (seq errors)
         (throw (ex-info (str "Invalid " (name type) " artifact")
                         {:code :invalid-artifact :errors errors}))))
     (let [manifest (read-manifest root)]
       (when (and (some? expected-revision)
                  (not= expected-revision (:revision manifest)))
         (throw (ex-info "Study changed since it was loaded"
                         {:code :revision-conflict
                          :expected expected-revision
                          :actual (:revision manifest)})))
       (let [id (next-artifact-id manifest type)
             relative (format "%s/%s-v%03d.edn" directory prefix
                              (inc (count (filter #(= type (:type %))
                                                 (:artifacts manifest)))))
             path (resolve-path root relative)
             content (if (= type :model)
                       data
                       (assoc data
                              :plimsoll.study/artifact-version 1
                              :artifact/id id
                              :artifact/type type
                              :artifact/created-at (now)
                              :artifact/parents (vec parents)))]
         (when (Files/exists path (make-array LinkOption 0))
           (throw (ex-info (str "Artifact already exists: " relative)
                           {:code :immutable-artifact-exists :path relative})))
         (write-edn! path content)
         (let [descriptor {:id id
                           :type type
                           :path relative
                           :sha256 (sha256-file path)
                           :bytes (Files/size path)
                           :created-at (now)
                           :parents (vec parents)}
               active-key (case type
                            :agent-request :agent-request
                            :agent-proposals :agent-proposals
                            type)]
           (register-artifact! root descriptor expected-revision active-key)
           descriptor))))))

(defn save-model!
  [root model-value parents expected-revision]
  (let [prepared (model/prepare-model model-value)]
    (when-not (:valid? prepared)
      (throw (ex-info "Generated baseline is not a valid schema-v2 model"
                      {:code :invalid-baseline :errors (:errors prepared)})))
    (save-edn-artifact! root :model model-value parents expected-revision)))

(defn status [root]
  (let [manifest (read-manifest root)
        active (:active manifest)
        stage (cond
                (:run active) :solved
                (:model active) :baseline
                (:assumptions active) :review
                (:discovery active) :discovery
                :else :created)]
    {:schemaVersion schema-version
     :valid (empty? (manifest-errors manifest))
     :study (:id manifest)
     :title (:title manifest)
     :revision (:revision manifest)
     :stage stage
     :active active
     :artifactCount (count (:artifacts manifest))}))

(defn validate-study
  "Validate the manifest, registered paths/checksums, and typed EDN artifacts."
  [root]
  (try
    (let [manifest (read-manifest root)
          errors
          (vec
           (concat
            (manifest-errors manifest)
            (mapcat
             (fn [[index descriptor]]
               (try
                 (let [path (resolve-path root (:path descriptor))]
                   (concat
                    (when-not (Files/isRegularFile path (make-array LinkOption 0))
                      [(issue [:artifacts index :path] :artifact-not-found
                              "Registered artifact file is missing")])
                    (when (and (Files/isRegularFile path (make-array LinkOption 0))
                               (not= (:sha256 descriptor) (sha256-file path)))
                      [(issue [:artifacts index :sha256] :checksum-mismatch
                              "Artifact checksum does not match the manifest")])
                    (when (and (not= :import (:type descriptor))
                               (Files/isRegularFile path (make-array LinkOption 0)))
                      (if (= :model (:type descriptor))
                        (let [result (model/prepare-model (read-one-edn path))]
                          (when-not (:valid? result)
                            [(issue [:artifacts index] :invalid-model-artifact
                                    "Baseline model no longer validates"
                                    (:errors result))]))
                        (let [data (read-one-edn path)]
                          (artifact-data-errors (:type descriptor) data))))))
                 (catch Exception error
                   [(issue [:artifacts index] :invalid-artifact
                           (.getMessage error))])))
             (map-indexed vector (:artifacts manifest)))))]
      {:schemaVersion schema-version
       :valid (empty? errors)
       :study (:id manifest)
       :revision (:revision manifest)
       :errors errors})
    (catch Exception error
      {:schemaVersion schema-version
       :valid false
       :errors [(issue [] (or (:code (ex-data error)) :invalid-study)
                      (.getMessage error))]})))
