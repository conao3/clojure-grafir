(ns leaderboard.player
  (:require
    [conao3.clantic :as c]))


(def player
  {:name :string
   :score [:default :int 0]
   :nickname [:optional :string]
   :contact :string})


(defn preview-score
  [{:keys [row]} _ _]
  (let [value (c/validate player row)]
    (inc (:score value))))
