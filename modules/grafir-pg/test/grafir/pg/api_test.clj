(ns grafir.pg.api-test
  "Snapshot of the stable public API: every public var and its arities. A change
   here is a change of the published contract, so it also needs a CHANGELOG.md
   entry."
  (:require
    [clojure.test :refer [deftest is]]
    [grafir.pg.core]))


(def ^:private stable-api
  "Namespace -> public symbol -> arities, or :value for a var that is not a fn."
  {'grafir.pg.core
   {'adapter [0 1]
    'compile-child-batch-select [1]
    'compile-root-select [1]
    'decode-cursor [1]
    'encode-cursor [1]
    'with-consistent-read [2 3]}})


(defn- var-shape
  [v]
  (if-let [arglists (:arglists (meta v))]
    (vec (sort (map count arglists)))
    :value))


(deftest stable-api-snapshot-test
  (doseq [[ns-sym expected] stable-api]
    (is (= expected
           (update-vals (ns-publics ns-sym) var-shape))
        (str ns-sym))))


(deftest stable-api-docstring-test
  (doseq [[ns-sym _] stable-api
          [sym v] (ns-publics ns-sym)]
    (is (string? (:doc (meta v)))
        (str ns-sym "/" sym " has a docstring"))))
