(ns runner
  "Grafir differential test oracle runner.
   Reads JSON test cases on stdin ({:cases [{:id :query :variables :operationName}]}),
   executes each case against a shared rich schema using grafir.core/execute,
   and writes JSON results to stdout."
  (:require
    [clojure.data.json :as json]
    [clojure.string :as str]
    [grafir.core :as grafir]))


(def ^:private iso-date-re #"^\d{4}-\d{2}-\d{2}$")


(defn- valid-date-str?
  [v]
  (and (string? v) (boolean (re-matches iso-date-re v))))


(def ^:private users-data
  {"u-alice" {:__typename "User"
              :id "u-alice"
              :name "Alice"
              :role "ADMIN"
              :nickname "ali"
              :joinedOn "2026-01-15"
              :friend-ids ["u-bob"]
              :strictTag "ok-alice"
              :brokenBox {:mustExist nil}}
   "u-bob" {:__typename "User"
            :id "u-bob"
            :name "Bob"
            :role "EDITOR"
            :nickname nil
            :joinedOn "2026-02-20"
            :friend-ids []
            :strictTag "ok-bob"
            :brokenBox {:mustExist "fine"}}
   "u-broken" {:__typename "User"
               :id "u-broken"
               :name "Broken"
               :role "MEMBER"
               :nickname nil
               :joinedOn "2026-03-01"
               :friend-ids []
               :strictTag nil
               :brokenBox nil}})


(def ^:private ordered-users
  [(get users-data "u-alice")
   (get users-data "u-bob")])


(def ^:private articles-data
  {"a-1" {:__typename "Article"
          :id "a-1"
          :title "GraphQL Differential Testing"
          :author-id "u-alice"
          :publishedOn "2026-09-01"
          :tags ["graphql" "clojure"]}})


(def ^:private pets-data
  [{:__typename "Dog" :name "Rex" :owner-id "u-alice" :toy {:mustExist "squeaker" :oldLabel "bone"}}
   {:__typename "Cat" :name "Mittens" :owner-id "u-bob" :vet-id "u-alice"}])


(defn- build-schema
  [mutation-counter]
  (grafir/compile-schema
    {:directives
     {:tag {:locations #{:QUERY :FIELD :FRAGMENT_SPREAD :INLINE_FRAGMENT :FRAGMENT_DEFINITION}
            :args {:name {:type [:non-null :String]}}
            :repeatable? true}}
     :types
     {:Date
      {:kind :scalar
       :parse-literal (fn [node]
                        (if (and (= :string (:kind node))
                                 (valid-date-str? (:value node)))
                          (:value node)
                          (throw (ex-info "Invalid Date literal"
                                          {:grafir/error-kind :coercion
                                           :grafir/public? true}))))
       :parse-value (fn [v]
                      (if (valid-date-str? v)
                        v
                        (throw (ex-info "Invalid Date value"
                                        {:grafir/error-kind :coercion
                                         :grafir/public? true}))))
       :serialize (fn [v]
                    (if (valid-date-str? v)
                      v
                      (throw (ex-info "Invalid Date output"
                                      {:grafir/error-kind :serialization
                                       :grafir/public? true}))))}

      :Role
      {:kind :enum
       :values [:ADMIN :EDITOR :MEMBER {:name :GUEST :deprecation-reason "No guest role"}]}

      :Node
      {:kind :interface
       :fields {:id {:type [:non-null :ID]}}}

      :Named
      {:kind :interface
       :fields {:name {:type [:non-null :String]}}}

      :BrokenBox
      {:kind :object
       :fields {:mustExist {:type [:non-null :String]
                            :args {:legacy {:type :Boolean :deprecation-reason "Unused"}
                                   :mode {:type :String}}}
                :oldLabel {:type :String
                           :deprecation-reason "Use mustExist"}}}

      :User
      {:kind :object
       :interfaces [:Node :Named]
       :fields {:id {:type [:non-null :ID]}
                :name {:type [:non-null :String]}
                :role {:type [:non-null :Role]}
                :nickname {:type :String}
                :joinedOn {:type :Date}
                :friends {:type [:non-null [:list [:non-null :User]]]
                          :resolve (fn [_ _ u]
                                     (mapv #(get users-data %) (:friend-ids u)))}
                :nullableFriends {:type [:list [:non-null :User]]
                                  :resolve (fn [_ _ u]
                                             (mapv #(get users-data %) (:friend-ids u)))}
                :strictTag {:type [:non-null :String]}
                :brokenBox {:type :BrokenBox}}}

      :Article
      {:kind :object
       :interfaces [:Node]
       :fields {:id {:type [:non-null :ID]}
                :title {:type [:non-null :String]}
                :author {:type [:non-null :User]
                         :resolve (fn [_ _ a]
                                    (get users-data (:author-id a)))}
                :publishedOn {:type :Date}
                :tags {:type [:non-null [:list [:non-null :String]]]}}}

      :SearchResult
      {:kind :union
       :members [:User :Article]}

      :Pet
      {:kind :interface
       :fields {:name {:type [:non-null :String]}
                :owner {:type [:non-null :User]}}}

      :Dog
      {:kind :object
       :interfaces [:Pet]
       :fields {:name {:type [:non-null :String]}
                :owner {:type [:non-null :User]
                        :resolve (fn [_ _ p]
                                   (get users-data (:owner-id p)))}
                :toy {:type :BrokenBox}}}

      :Cat
      {:kind :object
       :interfaces [:Pet]
       :fields {:name {:type [:non-null :String]}
                :owner {:type [:non-null :User]
                        :resolve (fn [_ _ p]
                                   (get users-data (:owner-id p)))}
                :vet {:type :User
                      :resolve (fn [_ _ p]
                                 (when-let [vid (:vet-id p)]
                                   (get users-data vid)))}}}

      :UserFilter
      {:kind :input-object
       :fields {:role {:type :Role}
                :legacyFlag {:type :Boolean :deprecation-reason "Removed"}
                :minNameLen {:type :Int :default 0}
                :joinedAfter {:type :Date}}}

      :UserLookup
      {:kind :input-object
       :one-of? true
       :fields {:id {:type :ID}
                :name {:type :String}}}

      :MutationResult
      {:kind :object
       :fields {:step {:type [:non-null :Int]}
                :label {:type [:non-null :String]}
                :counter {:type [:non-null :Int]}}}

      :Query
      {:kind :object
       :fields
       {:ping {:type [:non-null :String]
               :resolve (fn [_ _ _] "pong")}
        :pets {:type [:non-null [:list [:non-null :Pet]]]
               :resolve (fn [_ _ _] pets-data)}
        :user {:type :User
               :args {:id {:type [:non-null :ID]}}
               :resolve (fn [_ {:keys [id]} _]
                          (get users-data (str id)))}
        :users {:type [:non-null [:list [:non-null :User]]]
                :args {:filter {:type :UserFilter}
                       :limit {:type :Int :default 10}}
                :resolve (fn [_ {:keys [filter limit]} _]
                           (let [role-f (some-> (:role filter) name)
                                 min-len (or (:minNameLen filter) 0)
                                 after-f (:joinedAfter filter)
                                 filtered (cond->> ordered-users
                                            role-f (clojure.core/filter #(= role-f (:role %)))
                                            (pos? (long min-len)) (clojure.core/filter #(>= (count (:name %)) (long min-len)))
                                            after-f (clojure.core/filter #(pos? (compare (:joinedOn %) after-f))))]
                             (vec (take (or limit 10) filtered))))}
        :lookupUser {:type :User
                     :args {:by {:type [:non-null :UserLookup]}}
                     :resolve (fn [_ {:keys [by]} _]
                                (cond
                                  (:id by) (get users-data (str (:id by)))
                                  (:name by) (first (clojure.core/filter #(= (:name by) (:name %)) ordered-users))
                                  :else nil))}
        :node {:type :Node
               :args {:id {:type [:non-null :ID]}}
               :resolve (fn [_ {:keys [id]} _]
                          (or (get users-data (str id))
                              (get articles-data (str id))))}
        :search {:type [:non-null [:list [:non-null :SearchResult]]]
                 :args {:term {:type [:non-null :String]}}
                 :resolve (fn [_ {:keys [term]} _]
                            (let [t (str/lower-case term)
                                  us (clojure.core/filter #(str/includes? (str/lower-case (:name %)) t) ordered-users)
                                  as (clojure.core/filter #(str/includes? (str/lower-case (:title %)) t) (vals articles-data))]
                              (vec (concat us as))))}
        :echoInt {:type [:non-null :Int]
                  :args {:n {:type [:non-null :Int]}}
                  :resolve (fn [_ {:keys [n]} _] n)}
        :echoDate {:type [:non-null :Date]
                   :args {:d {:type [:non-null :Date]}}
                   :resolve (fn [_ {:keys [d]} _] d)}
        :echoList {:type [:list [:non-null :String]]
                   :args {:xs {:type [:list [:non-null :String]]}}
                   :resolve (fn [_ {:keys [xs]} _] xs)}
        :boomRoot {:type [:non-null :String]
                   :resolve (fn [_ _ _] nil)}
        :boomNullable {:type :String
                       :resolve (fn [_ _ _]
                                  (throw (ex-info "Boom nullable"
                                                  {:grafir/public? true})))}
        :boomListItem {:type [:list [:non-null :String]]
                       :resolve (fn [_ _ _] ["ok" nil "after"])}
        :boomNonNullListItem {:type [:non-null [:list [:non-null :String]]]
                              :resolve (fn [_ _ _] ["ok" nil])}
        :nestedBubble {:type :User
                       :resolve (fn [_ _ _] (get users-data "u-broken"))}
        :deepBubble {:type :User
                     :resolve (fn [_ _ _] (get users-data "u-alice"))}}}

      :Mutation
      {:kind :object
       :fields
       {:recordStep {:type [:non-null :MutationResult]
                     :auth :allow
                     :args {:label {:type [:non-null :String]}}
                     :resolve (fn [_ {:keys [label]} _]
                                (let [n (swap! mutation-counter inc)]
                                  {:step n :label label :counter n}))}
        :brokenStep {:type [:non-null :MutationResult]
                     :auth :allow
                     :resolve (fn [_ _ _]
                                (let [n (swap! mutation-counter inc)]
                                  {:step n :label nil :counter n}))}
        :failStep {:type :MutationResult
                   :auth :allow
                   :args {:label {:type [:non-null :String]}}
                   :resolve (fn [_ {:keys [label]} _]
                              (swap! mutation-counter inc)
                              (throw (ex-info (str "Failed step: " label)
                                              {:grafir/public? true})))}}}}}))


(defn -main
  [& _args]
  (let [input-str (slurp *in*)
        payload (json/read-str input-str)
        cases (get payload "cases")
        mutation-counter (atom 0)
        schema (build-schema mutation-counter)
        results (mapv
                  (fn [tc]
                    (reset! mutation-counter 0)
                    (let [id (get tc "id")
                          query (get tc "query")
                          variables (get tc "variables")
                          op-name (get tc "operationName")
                          opts (cond-> {}
                                 (some? variables) (assoc :variables variables)
                                 (some? op-name) (assoc :operation-name op-name))
                          res (grafir/execute schema query opts)]
                      {:id id
                       :result (assoc res :mutationCount @mutation-counter)}))
                  cases)]
    (println (json/write-str {:results results}))
    (flush)))
