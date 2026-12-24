(ns grafir.error-test
  (:require
    [clojure.java.io :as io]
    [clojure.set :as set]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [grafir.error :as error]))


(set! *warn-on-reflection* true)


(def ^:private error-doc
  (delay (slurp "docs/errors.md")))


(defn- source-text
  []
  (->> ["modules/grafir/src" "modules/grafir-pg/src"]
       (mapcat #(file-seq (io/file %)))
       (filter #(str/ends-with? (str %) ".clj"))
       (map slurp)
       (str/join "\n")))


(deftest code-catalog-is-documented-test
  (let [section (second (re-find #"(?s)## Error codes\n(.*?)\n## " @error-doc))
        documented (set (map second (re-seq #"(?m)^\| `([A-Z_]+)` \|" section)))]
    (is (= (set (keys error/codes)) documented))))


(deftest emitted-codes-are-in-the-catalog-test
  (let [emitted (into (set (vals error/default-codes))
                      (map second)
                      (re-seq #":code \"([A-Z_]+)\"" (source-text)))]
    (is (empty? (set/difference emitted (set (keys error/codes)))))))


(deftest setup-errors-are-documented-test
  (let [thrown (set (map second (re-seq #":grafir/error\s+(:[a-z0-9-]+)" (source-text))))
        documented (set (map second (re-seq #"`(:[a-z0-9-]+)`" @error-doc)))]
    (is (empty? (set/difference thrown documented)))))


(deftest public-error-test
  (testing "the kind supplies the default code"
    (is (= {:grafir/public? true
            :grafir/error-kind :timeout
            :extensions {:code "TIMEOUT"}}
           (ex-data (error/public-error :timeout "late")))))
  (testing "explicit code, extensions, data, and cause"
    (let [cause (RuntimeException. "why")
          e (error/public-error :cost-limit "too much"
                                {:code "BUDGET_EXCEEDED"
                                 :extensions {:violations []}
                                 :data {:grafir/http-status 400}
                                 :cause cause})]
      (is (= {:grafir/public? true
              :grafir/error-kind :cost-limit
              :grafir/http-status 400
              :extensions {:code "BUDGET_EXCEEDED" :violations []}}
             (ex-data e)))
      (is (identical? cause (ex-cause e))))))


(deftest format-request-errors-test
  (testing "an unexpected exception is masked"
    (is (= [[{:message "Internal server error"
              :extensions {:code "INTERNAL_SERVER_ERROR"}}]
            false]
           (error/format-request-errors (ex-info "secret table name" {})))))
  (testing "a validation failure without an error list still reports its message"
    (is (= [[{:message "Unsupported operation type: subscription"
              :extensions {:code "GRAPHQL_VALIDATION_FAILED"}}]
            true]
           (error/format-request-errors
             (ex-info "Unsupported operation type: subscription"
                      {:grafir/error-kind :validation
                       :grafir/public? true}))))))
