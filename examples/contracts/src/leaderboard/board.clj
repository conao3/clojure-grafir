(ns leaderboard.board
  (:require
    [clojure.string :as str]
    [conao3.clantic :as c]
    [grafir.core :as g]
    [leaderboard.player :as player]))


(def decoder (c/compile-decoder player/player))


(defn read-player
  [{:keys [row]} _ _]
  (let [{:keys [ok error]} (c/decode-result decoder row)]
    (cond
      error (g/business-error :InvalidPlayer {:code (name (:code (first error)))})
      ;; GraphQL Int has a narrower range than a JVM integer.
      (not (<= Integer/MIN_VALUE (:score ok) Integer/MAX_VALUE))
      (g/business-error :InvalidPlayer {:code "score-out-of-range"})
      :else ok)))


(def schema
  (g/compile-schema
    {:malli/registry {:leaderboard/player (c/output-schema decoder)}
     :type-mappers {:int :Int}
     :types {:Player {:malli/ref :leaderboard/player :expose [:name :score :nickname]}
             :InvalidPlayer {:fields {:code {:type [:non-null :String]}}}
             :Query {:fields {:player {:type :Player :errors [:InvalidPlayer] :resolve read-player}
                              :preview {:type :Int :resolve player/preview-score}}}}}))


(def query
  "{ player { __typename ... on Player { name score nickname } ... on InvalidPlayer { code } } }")


(def store (g/trusted-store schema {:player query}))


(defn- request
  [row]
  (g/execute schema query {:ctx {:row row}}))


(defn -main
  [& _]
  (let [row {:name "Ada" :contact "private" :unexpected "drop"}
        example (assoc row :score "41")
        valid (request example)
        invalid (request (assoc row :score "private-value"))]
    (assert (= {:data {:player {:__typename "Player" :name "Ada" :score 41 :nickname nil}}} valid))
    (assert (= {:data {:preview 42}} (g/execute schema "{ preview }" {:ctx {:row example}})))
    (assert (= 0 (get-in (request row) [:data :player :score])))
    (assert (= "invalid-value" (get-in (request (assoc row :score nil)) [:data :player :code])))
    (assert (= "score-out-of-range" (get-in (request (assoc row :score 2147483648)) [:data :player :code])))
    (assert (= {:data {:player {:__typename "InvalidPlayer" :code "invalid-value"}}} invalid))
    (assert (not (str/includes? (g/print-sdl schema) "contact")))
    (assert (seq (:errors (g/execute schema "{ player { ... on Player { contact } } }"))))
    (prn valid)
    (prn invalid)))
