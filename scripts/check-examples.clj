;; Execute the Clojure blocks of each supplied, trusted Markdown file in order.
(ns check-examples
  (:require
    [clojure.string :as str]))


(doseq [[i path] (map-indexed vector *command-line-args*)]
  (let [blocks (map second (re-seq #"(?ms)^```clojure\r?\n(.*?)^```\r?$" (slurp path)))]
    (when (empty? blocks)
      (throw (ex-info "No Clojure examples" {:path path})))
    (println "Checking" path "(" (count blocks) "blocks )")
    (binding [*ns* (create-ns (symbol (str "example" i)))]
      (clojure.core/refer 'clojure.core)
      (load-string (str/join "\n" blocks)))))
