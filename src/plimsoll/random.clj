(ns plimsoll.random
  "External, reproducible pseudorandom source configuration."
  (:require [clojure.string :as str])
  (:import [java.nio ByteBuffer ByteOrder]
           [java.nio.charset StandardCharsets]
           [java.security MessageDigest SecureRandom]
           [org.apache.commons.rng.simple RandomSource]))

(def algorithm "XO_RO_SHI_RO_128_PP")
(def library-version "1.7")
(def seed-pattern #"(?i)^[0-9a-f]{32}$")

(defn- bytes->hex [^bytes bytes]
  (apply str (map #(format "%02x" (bit-and 0xff %)) bytes)))

(defn generate-seed
  "Generate a non-zero native 128-bit seed as lowercase hexadecimal."
  []
  (let [secure (SecureRandom.)]
    (loop []
      (let [bytes (byte-array 16)]
        (.nextBytes secure bytes)
        (let [seed (bytes->hex bytes)]
          (if (= seed (apply str (repeat 32 "0"))) (recur) seed))))))

(defn normalize-seed [seed]
  (let [seed (some-> seed str str/lower-case)]
    (when-not (and seed (re-matches seed-pattern seed))
      (throw (ex-info "Seed must be exactly 32 hexadecimal characters"
                      {:seed seed})))
    (when (= seed (apply str (repeat 32 "0")))
      (throw (ex-info "The all-zero RNG seed is not allowed" {:seed seed})))
    seed))

(defn seed->longs [seed]
  (let [seed (normalize-seed seed)
        bytes (byte-array 16)]
    (dotimes [i 16]
      (aset-byte bytes i (unchecked-byte (Integer/parseInt (subs seed (* i 2) (+ 2 (* i 2))) 16))))
    (let [buffer (doto (ByteBuffer/wrap bytes) (.order ByteOrder/BIG_ENDIAN))]
      (long-array [(.getLong buffer) (.getLong buffer)]))))

(defn derive-seed
  "Derive a stable, non-zero 128-bit replication seed from a base seed and
  zero-based replication index. The derivation is independent of scheduling."
  [base-seed replication-index]
  (let [base-seed (normalize-seed base-seed)
        index (long replication-index)
        digest (doto (MessageDigest/getInstance "SHA-256")
                 (.update (.getBytes (str "plimsoll/replication/v1:" base-seed ":" index)
                                     StandardCharsets/UTF_8)))
        candidate (subs (bytes->hex (.digest digest)) 0 32)]
    ;; SHA-256 producing 128 zero bits is fantastically unlikely, but the RNG's
    ;; seed contract is total and explicitly excludes that value.
    (if (= candidate (apply str (repeat 32 "0")))
      (derive-seed base-seed (inc index))
      candidate)))

(defn provider [seed]
  (.create RandomSource/XO_RO_SHI_RO_128_PP (seed->longs seed) (object-array 0)))
