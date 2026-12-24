(ns ^:no-doc grafir.deadline
  "Request deadlines as System/nanoTime values, shared by validation, planning,
   execution, and the HTTP handler."
  (:require
    [grafir.error :as error]))


(set! *warn-on-reflection* true)


(def ^:private ^:const max-timeout-ms
  "Clamp that keeps the nanosecond arithmetic within a long."
  4611686018427)


(defn now-ns
  []
  (System/nanoTime))


(defn elapsed-ms
  [^long start-ns]
  (/ (double (- (now-ns) start-ns)) 1000000.0))


(defn from-timeout
  "Deadline timeout-ms after start-ns, or nil without a timeout. A timeout that
   is not a number is a configuration error."
  [^long start-ns timeout-ms]
  (when (some? timeout-ms)
    (when (or (not (number? timeout-ms))
              (and (float? timeout-ms) (Double/isNaN (double timeout-ms))))
      (throw (ex-info (str "Invalid :timeout-ms option: " (pr-str timeout-ms))
                      {:grafir/error-kind :invalid-option})))
    (let [clamped (cond
                    (>= timeout-ms max-timeout-ms) max-timeout-ms
                    (<= timeout-ms (- max-timeout-ms)) (- max-timeout-ms)
                    :else (long (Math/ceil (double timeout-ms))))]
      (unchecked-add start-ns (* clamped 1000000)))))


(defn check!
  "Throws the public cancellation error when the thread is interrupted (keeping
   the interrupt flag) and the public timeout error after deadline-ns."
  [deadline-ns]
  (when (Thread/interrupted)
    (.interrupt (Thread/currentThread))
    (throw (error/cancelled-error)))
  (when (and deadline-ns (pos? (unchecked-subtract (long (now-ns)) (long deadline-ns))))
    (throw (error/timeout-error))))


(defn remaining-ms
  "Remaining whole milliseconds (zero or negative once passed), or nil without
   a deadline."
  [deadline-ns]
  (when (some? deadline-ns)
    (long (Math/ceil (/ (double (unchecked-subtract (long deadline-ns) (long (now-ns))))
                        1000000.0)))))


(defn step-timeout-ms
  "Remaining budget for one adapter step, at least 1 so adapters never read 0
   as \"no timeout\", or nil without a deadline."
  [deadline-ns]
  (when (some? deadline-ns)
    (max 1 (long (remaining-ms deadline-ns)))))
