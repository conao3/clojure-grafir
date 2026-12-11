(ns grafir.schema.malli-input-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [grafir.exec :as exec]
    [grafir.gql.sdl-printer :as sdl-printer]
    [grafir.schema.core :as schema]))


(defn- input-schema
  [seen]
  (schema/compile-schema
    {:auth-mode :permissive
     :malli/registry
     {:domain/address [:map
                       [:city [:string {:min 2}]]
                       [:zip [:re #"^\d{5}$"]]]
      :domain/new-user [:map
                        [:name [:string {:min 1 :max 100}]]
                        [:age [:int {:min 0}]]
                        [:nickname {:optional true} [:string {:min 3}]]
                        [:role [:enum :ADMIN :MEMBER]]
                        [:tags {:optional true} [:vector [:string {:min 1}]]]
                        [:externalId :uuid]
                        [:address [:ref :domain/address]]
                        [:password-hash :string]
                        [:secret {:grafir/exclude true} :string]]
      :domain/lookup [:map
                      [:id {:optional true} :gql/id]
                      [:email {:optional true} [:string {:min 3}]]]
      :domain/profile [:map
                       [:bio [:maybe [:string {:min 2}]]]
                       [:handle [:string {:min 2}]]
                       [:website [:string {:min 4}]]]
      :domain/contact [:map
                       [:phone [:string {:min 5}]]
                       [:fax [:string {:min 5}]]]}
     :type-mappers {:int :Int :uuid :ID}
     :types {:AddressInput {:kind :input-object
                            :malli/ref :domain/address}
             :NewUserInput {:kind :input-object
                            :malli/ref :domain/new-user
                            :exclude [:password-hash]}
             :UserLookup {:kind :input-object
                          :malli/ref :domain/lookup
                          :one-of? true}
             :ProfileInput {:kind :input-object
                            :malli/ref :domain/profile
                            :fields {:website {:type :String}}}
             :ContactInput {:kind :input-object
                            :malli/ref :domain/contact
                            :one-of? true}
             :Query {:fields {:find {:type :String
                                     :args {:by {:type [:non-null :UserLookup]}}
                                     :resolve (fn [_ args _] (reset! seen args) "found")}
                              :profile {:type :String
                                        :args {:p {:type :ProfileInput}
                                               :c {:type :ContactInput}}
                                        :resolve (fn [_ args _] (reset! seen args) "profiled")}
                              :search {:type :String
                                       :args {:term {:type [:non-null :String]
                                                     :malli/schema [:string {:min 2 :max 10}]}}
                                       :resolve (fn [_ args _] (reset! seen args) "ok")}}}
             :Mutation {:fields {:createUser {:type :String
                                              :auth :allow
                                              :args {:input {:type [:non-null :NewUserInput]}}
                                              :resolve (fn [_ args _] (reset! seen args) "created")}}}}}))


(def ^:private valid-input
  "{name: \"Ann\", age: 3, role: ADMIN, externalId: \"550e8400-e29b-41d4-a716-446655440000\", address: {city: \"Oslo\", zip: \"12345\"}}")


(deftest malli-input-object-expansion-test
  (let [s (input-schema (atom nil))
        fields (:fields (schema/get-type s :NewUserInput))]
    (testing "expands exposed Malli keys into input fields"
      (is (= :input-object (:kind (schema/get-type s :NewUserInput))))
      (is (= #{:name :age :nickname :role :tags :externalId :address} (set (keys fields))))
      (is (= [:non-null :String] (:type (:name fields))))
      (is (= [:non-null :Int] (:type (:age fields))))
      (is (= :String (:type (:nickname fields))))
      (is (= [:list [:non-null :String]] (:type (:tags fields))))
      (is (= [:non-null :ID] (:type (:externalId fields))))
      (is (= [:non-null :AddressInput] (:type (:address fields))))
      (is (= :enum (:kind (schema/get-type s :NewUserInputRole)))))
    (testing "@oneOf input objects from Malli keep every field nullable"
      (let [lookup (schema/get-type s :UserLookup)]
        (is (true? (:one-of? lookup)))
        (is (= :ID (get-in lookup [:fields :id :type])))))
    (testing "the SDL printer renders the expanded input object"
      (let [sdl (sdl-printer/print-schema s)]
        (is (re-find #"input NewUserInput \{" sdl))
        (is (re-find #"input UserLookup @oneOf" sdl))))))


(deftest malli-input-object-domain-validation-test
  (let [seen (atom nil)
        s (input-schema seen)]
    (testing "a valid input passes coercion and domain validation"
      (let [res (exec/execute s (str "mutation { createUser(input: " valid-input ") }"))]
        (is (= {:data {:createUser "created"}} res))
        (is (= "Ann" (get-in @seen [:input :name])))
        (is (= "ADMIN" (get-in @seen [:input :role])))))

    (testing "explicit null on an optional key is treated as absent"
      (let [res (exec/execute s (str "mutation { createUser(input: "
                                     "{name: \"Ann\", age: 3, role: MEMBER, nickname: null, "
                                     "externalId: \"x\", address: {city: \"Oslo\", zip: \"12345\"}}) }"))]
        (is (= {:data {:createUser "created"}} res))))

    (testing "domain constraint failures are BAD_USER_INPUT errors before execution"
      (reset! seen nil)
      (let [res (exec/execute s (str "mutation { createUser(input: "
                                     "{name: \"\", age: -1, role: ADMIN, externalId: \"x\", "
                                     "address: {city: \"Oslo\", zip: \"12345\"}}) }"))
            err (first (:errors res))]
        (is (nil? @seen))
        (is (not (contains? res :data)))
        (is (= 1 (count (:errors res))))
        (is (= "BAD_USER_INPUT" (get-in err [:extensions :code])))
        (is (= ["input"] (get-in err [:extensions :argumentPath])))
        (is (= #{["input" "name"] ["input" "age"]}
               (set (map :path (get-in err [:extensions :problems])))))
        (is (every? string? (map :message (get-in err [:extensions :problems]))))))

    (testing "nested input objects validate against their own Malli schema"
      (let [res (exec/execute s (str "mutation { createUser(input: "
                                     "{name: \"Ann\", age: 1, role: ADMIN, externalId: \"x\", "
                                     "address: {city: \"Oslo\", zip: \"12\"}}) }"))]
        (is (= [["input" "address" "zip"]]
               (mapv :path (get-in res [:errors 0 :extensions :problems]))))))

    (testing "variables are validated the same way"
      (let [res (exec/execute s "mutation M($i: NewUserInput!) { createUser(input: $i) }"
                              {:variables {"i" {"name" "Ann" "age" 1 "role" "ADMIN"
                                                "externalId" "x" "tags" ["ok" ""]
                                                "address" {"city" "Oslo" "zip" "12345"}}}})]
        (is (= [["i" "tags" 1]]
               (mapv :path (get-in res [:errors 0 :extensions :problems]))))))

    (testing "argument-level :malli/schema validates coerced scalar arguments"
      (is (= {:data {:search "ok"}} (exec/execute s "{ search(term: \"abc\") }")))
      (let [res (exec/execute s "{ search(term: \"a\") }")]
        (is (= ["term"] (get-in res [:errors 0 :extensions :argumentPath])))
        (is (= "BAD_USER_INPUT" (get-in res [:errors 0 :extensions :code])))))

    (testing "omitted nullable fields ([:maybe T], nullable overrides, @oneOf members) pass validation"
      (is (= {:data {:profile "profiled"}} (exec/execute s "{ profile(p: {handle: \"ab\"}) }")))
      (is (= {:data {:profile "profiled"}} (exec/execute s "{ profile(p: {handle: \"ab\", bio: null}) }")))
      (is (= {:data {:profile "profiled"}} (exec/execute s "{ profile(c: {phone: \"12345\"}) }")))
      (is (= [["p" "handle"]]
             (mapv :path (get-in (exec/execute s "{ profile(p: {handle: \"a\", bio: \"okay\"}) }")
                                 [:errors 0 :extensions :problems]))))
      (is (= [["c" "phone"]]
             (mapv :path (get-in (exec/execute s "{ profile(c: {phone: \"1\"}) }")
                                 [:errors 0 :extensions :problems])))))

    (testing "@oneOf Malli input objects validate the provided member"
      (is (= {:data {:find "found"}} (exec/execute s "{ find(by: {email: \"a@b\"}) }")))
      (is (= "BAD_USER_INPUT"
             (get-in (exec/execute s "{ find(by: {email: \"a\"}) }") [:errors 0 :extensions :code]))))))


(deftest malli-input-object-compile-errors-test
  (testing "exposing an excluded or unknown key fails at compile time"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not found in Malli schema"
          (schema/compile-schema
            {:malli/registry {:domain/x [:map [:a :string]]}
             :types {:XInput {:kind :input-object :malli/ref :domain/x :expose [:b]}
                     :Query {:fields {:q {:type :String :args {:x {:type :XInput}}}}}}})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unmappable Malli type"
          (schema/compile-schema
            {:malli/registry {:domain/x [:map [:a [:map-of :string :string]]]}
             :types {:XInput {:kind :input-object :malli/ref :domain/x}
                     :Query {:fields {:q {:type :String :args {:x {:type :XInput}}}}}}}))))
  (testing "an object type and an input type may share one Malli ref"
    (let [s (schema/compile-schema
              {:auth-mode :permissive
               :malli/registry {:domain/x [:map [:a :string]]}
               :types {:X {:malli/ref :domain/x}
                       :XInput {:kind :input-object :malli/ref :domain/x}
                       :Query {:fields {:q {:type :X :args {:x {:type :XInput}}}}}}})]
      (is (= :object (:kind (schema/get-type s :X))))
      (is (= :input-object (:kind (schema/get-type s :XInput)))))))
