(ns grafir.api-test
  "Snapshot of the stable public API: every public var and its arities. A change
   here is a change of the published contract, so it also needs a CHANGELOG.md
   entry."
  (:require
    [clojure.test :refer [deftest is]]
    [grafir.adapter]
    [grafir.auth]
    [grafir.core]
    [grafir.http]))


(def ^:private stable-api
  "Namespace -> public symbol -> arities, or :value for a var that is not a fn."
  {'grafir.adapter
   {'DataSourceAdapter :value
    'FieldValueAdapter :value
    'OperationAdapter :value
    'PlanningAdapter :value
    'adapter? [1]
    'compile-field [5]
    'compile-type [4]
    'execute-step [4]
    'field-parent-key [2]
    'field-step-kind [2]
    'field-value-adapter? [1]
    'get-adapter [2]
    'invoke-compile-field [6]
    'invoke-compile-type [5]
    'invoke-execute-step [5]
    'invoke-plan-step [3]
    'invoke-validate-plan-field [5]
    'operation-adapter? [1]
    'plan-field-kind [2]
    'plan-parent-key [2]
    'plan-step [2]
    'planning-adapter? [1]
    'read-field-value [3]
    'require-adapter [2]
    'validate-plan-field [4]
    'wrap-operation [4]}
   'grafir.auth
   {'authenticated? [1]
    'ctx-user-id [1]
    'eval-record [3 4 5]
    'eval-record-outcome [3 4 5]
    'principal-keys :value
    'required-fields [1 2]
    'resolve-rule [1 2]
    'simplify-rule [2 3 4]
    'static-eval [2 3 4]
    'validate-rule [1 2]}
   'grafir.core
   {'analyze [2 3]
    'budget-report [2 3]
    'business-error [2 3]
    'compile-schema [1]
    'compile-sdl [1 2]
    'execute [2 3]
    'explain [2 3]
    'plan-diff [2]
    'plan-report [1]
    'print-sdl [1]
    'review-operations [2 3]
    'ring-handler [1]
    'trusted-store [2 3]
    'wrap-plan [1 2]}
   'grafir.http
   {'apq-cache-atom [0]
    'default-apq-max-entries :value
    'default-apq-max-entry-bytes :value
    'default-csrf-request-headers :value
    'default-max-batch-size :value
    'default-max-body-bytes :value
    'default-media-types :value
    'negotiate-media-type [1 2]
    'parse-accept [1]
    'ring-handler [1]
    'wrap-plan [1 2]}})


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
