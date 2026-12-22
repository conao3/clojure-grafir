(ns grafir.schema.malli-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [grafir.schema.core :as schema]))


(deftest malli-opt-in-overlay-test
  (testing "expands exposed Malli fields deterministically and excludes unexposed internal fields"
    (let [email-resolver (fn [_ _ parent] (:email parent))
          compiled
          (schema/compile-schema
            {:malli/registry
             {:domain/address [:map
                               [:city :string]]
              :domain/user [:map
                            [:id :gql/id]
                            [:email [:and :string [:fn (fn [s] (string? s))]]]
                            [:bio [:maybe :string]]
                            [:age [:maybe :gql/int32]]
                            [:score :double]
                            [:active :boolean]
                            [:role [:enum :ADMIN :MEMBER]]
                            [:tags [:vector :string]]
                            [:address [:ref :domain/address]]
                            [:createdAt :inst]
                            [:password-hash :string]]}
             :scalars {:DateTime {:parse-literal str :parse-value str :serialize str}}
             :type-mappers {:inst :DateTime}
             :types {:Address {:malli/ref :domain/address
                               :expose [:city]}
                     :User {:malli/ref :domain/user
                            :expose [:id :email :bio :age :score :active :role :tags :address :createdAt]
                            :fields {:email {:auth [:or [:role :admin] [:self :id]]
                                             :resolve email-resolver}}}
                     :Query {:fields {:user {:type :User}}}}})]
      ;; Internal :password-hash is never exposed
      (is (nil? (schema/get-field compiled :User :password-hash)))
      ;; Standard mappings
      (is (= [:non-null :ID] (:type (schema/get-field compiled :User :id))))
      (is (= [:non-null :String] (:type (schema/get-field compiled :User :email))))
      (is (= :String (:type (schema/get-field compiled :User :bio))))
      (is (= :Int (:type (schema/get-field compiled :User :age))))
      (is (= [:non-null :Float] (:type (schema/get-field compiled :User :score))))
      (is (= [:non-null :Boolean] (:type (schema/get-field compiled :User :active))))
      (is (= [:non-null :UserRole] (:type (schema/get-field compiled :User :role))))
      (is (= :enum (:kind (schema/get-type compiled :UserRole))))
      (is (= [:ADMIN :MEMBER] (mapv :name (:values (schema/get-type compiled :UserRole)))))
      (is (= [:non-null [:list [:non-null :String]]] (:type (schema/get-field compiled :User :tags))))
      (is (= [:non-null :Address] (:type (schema/get-field compiled :User :address))))
      (is (= [:non-null :DateTime] (:type (schema/get-field compiled :User :createdAt))))
      ;; Explicit field overrides merged
      (is (identical? email-resolver (:resolve (schema/get-field compiled :User :email))))
      (is (= #{:id} (:requires (schema/get-field compiled :User :email)))))))


(deftest malli-expose-implicit-fields-and-modes-test
  (testing ":fields keys present in Malli are exposed automatically without repeating them in :expose"
    (let [compiled (schema/compile-schema
                     {:malli/registry
                      {:domain/user [:map
                                     [:id :gql/id]
                                     [:email [:maybe :string]]
                                     [:password-hash :string]]}
                      :types {:User {:malli/ref :domain/user
                                     :expose [:id]
                                     :fields {:email {:auth [:or [:role :admin] [:self :id]]
                                                      :on-deny :mask}}}
                              :Query {:fields {:user {:type :User}}}}})]
      (is (= [:non-null :ID] (:type (schema/get-field compiled :User :id))))
      (is (= :String (:type (schema/get-field compiled :User :email))))
      (is (= :mask (:on-deny (schema/get-field compiled :User :email))))
      (is (nil? (schema/get-field compiled :User :password-hash)))))

  (testing ":exclude denylist exposes all other Malli fields and skips unmappable excluded fields"
    (let [compiled (schema/compile-schema
                     {:malli/registry
                      {:domain/user [:map
                                     [:id :gql/id]
                                     [:email :string]
                                     [:password-hash :string]
                                     [:internal-fn [:fn string?]]]}
                      :types {:User {:malli/ref :domain/user
                                     :exclude [:password-hash :internal-fn]
                                     :fields {:email {:auth [:self :id]}}}
                              :Query {:fields {:user {:type :User}}}}})]
      (is (= [:non-null :ID] (:type (schema/get-field compiled :User :id))))
      (is (= [:non-null :String] (:type (schema/get-field compiled :User :email))))
      (is (nil? (schema/get-field compiled :User :password-hash)))
      (is (nil? (schema/get-field compiled :User :internal-fn)))))

  (testing "omitting both :expose and :exclude exposes all Malli fields except {:grafir/exclude true}"
    (let [compiled (schema/compile-schema
                     {:malli/registry
                      {:domain/user [:map
                                     [:id :gql/id]
                                     [:email :string]
                                     [:password-hash {:grafir/exclude true} :string]
                                     [:internal-token [:string {:grafir/exclude true}]]
                                     [:internal-fn {:grafir/exclude true} [:fn string?]]]}
                      :types {:User {:malli/ref :domain/user
                                     :fields {:email {:auth [:self :id]}
                                              :displayName {:type :String}}}
                              :Query {:fields {:user {:type :User}}}}})]
      (is (= [:non-null :ID] (:type (schema/get-field compiled :User :id))))
      (is (= [:non-null :String] (:type (schema/get-field compiled :User :email))))
      (is (= :String (:type (schema/get-field compiled :User :displayName))))
      (is (nil? (schema/get-field compiled :User :password-hash)))
      (is (nil? (schema/get-field compiled :User :internal-token)))
      (is (nil? (schema/get-field compiled :User :internal-fn)))))

  (testing "omitting both :expose and :exclude without metadata exposes all Malli fields"
    (let [compiled (schema/compile-schema
                     {:malli/registry
                      {:domain/address [:map
                                        [:city :string]
                                        [:zip [:maybe :string]]]}
                      :types {:Address {:malli/ref :domain/address}
                              :Query {:fields {:addr {:type :Address}}}}})]
      (is (= [:non-null :String] (:type (schema/get-field compiled :Address :city))))
      (is (= :String (:type (schema/get-field compiled :Address :zip)))))))


(deftest malli-validation-errors-test
  (testing "rejects empty or non-vector :expose and non-vector :exclude"
    (doseq [bad-def [{:malli/ref :domain/u :expose []}
                     {:malli/ref :domain/u :expose #{:id}}]]
      (is (thrown-with-msg?
            clojure.lang.ExceptionInfo #":expose must be a non-empty vector"
            (schema/compile-schema
              {:malli/registry {:domain/u [:map [:id :gql/id]]}
               :types {:U bad-def
                       :Query {:fields {:u {:type :U}}}}}))))
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #":exclude must be a vector"
          (schema/compile-schema
            {:malli/registry {:domain/u [:map [:id :gql/id]]}
             :types {:U {:malli/ref :domain/u :exclude #{:id}}
                     :Query {:fields {:u {:type :U}}}}}))))

  (testing "rejects specifying both :expose and :exclude"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"cannot specify both :expose and :exclude"
          (schema/compile-schema
            {:malli/registry {:domain/u [:map [:id :gql/id] [:secret :string]]}
             :types {:U {:malli/ref :domain/u :expose [:id] :exclude [:secret]}
                     :Query {:fields {:u {:type :U}}}}}))))

  (testing "rejects exposing or excluding fields absent from the Malli map"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"not found in Malli schema"
          (schema/compile-schema
            {:malli/registry {:domain/u [:map [:id :gql/id]]}
             :types {:U {:malli/ref :domain/u :expose [:id :nonexistent]}
                     :Query {:fields {:u {:type :U}}}}})))
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"not found in Malli schema"
          (schema/compile-schema
            {:malli/registry {:domain/u [:map [:id :gql/id]]}
             :types {:U {:malli/ref :domain/u :exclude [:nonexistent]}
                     :Query {:fields {:u {:type :U}}}}}))))

  (testing "rejects exposing or configuring Malli fields excluded by :exclude or {:grafir/exclude true}"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"marked \{:grafir/exclude true\}"
          (schema/compile-schema
            {:malli/registry {:domain/u [:map [:id :gql/id] [:secret {:grafir/exclude true} :string]]}
             :types {:U {:malli/ref :domain/u :expose [:id :secret]}
                     :Query {:fields {:u {:type :U}}}}})))
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"Cannot configure excluded Malli field"
          (schema/compile-schema
            {:malli/registry {:domain/u [:map [:id :gql/id] [:secret {:grafir/exclude true} :string]]}
             :types {:U {:malli/ref :domain/u
                         :fields {:secret {:auth [:role :admin]}}}
                     :Query {:fields {:u {:type :U}}}}})))
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"Cannot configure excluded Malli field"
          (schema/compile-schema
            {:malli/registry {:domain/u [:map [:id :gql/id] [:secret :string]]}
             :types {:U {:malli/ref :domain/u
                         :exclude [:secret]
                         :fields {:secret {:auth [:role :admin]}}}
                     :Query {:fields {:u {:type :U}}}}}))))

  (testing "rejects Malli object left with zero exposed fields"
    (is (thrown-with-msg?
          clojure.lang.ExceptionInfo #"has no exposed fields"
          (schema/compile-schema
            {:malli/registry {:domain/u [:map [:secret {:grafir/exclude true} :string]]}
             :types {:U {:malli/ref :domain/u}
                     :Query {:fields {:u {:type :U}}}}}))))

  (testing "rejects unmapped/unmappable Malli constructs without downgrading to JSON"
    (doseq [bad-schema [[:map [:x :int]]
                        [:map [:x [:map-of :string :string]]]
                        [:map [:x [:multi {:dispatch :type} [:a [:map [:type [:= :a]]]]]]]
                        [:map [:x [:fn string?]]]
                        [:map [:x [:enum "bad-name"]]]]]
      (is (thrown?
            clojure.lang.ExceptionInfo
            (schema/compile-schema
              {:malli/registry {:domain/bad bad-schema}
               :types {:Bad {:malli/ref :domain/bad :expose [:x]}
                       :Query {:fields {:b {:type :Bad}}}}}))
          (str "Expected unmappable schema to throw: " (pr-str bad-schema))))))


(deftest exclude-metadata-through-maybe
  (let [compiled (schema/compile-schema
                   {:malli/registry
                    {:domain/u [:map
                                [:id :gql/id]
                                [:token [:maybe [:string {:grafir/exclude true}]]]
                                [:andSecret [:and [:string {:grafir/exclude true}] [:fn string?]]]
                                [:nested [:maybe [:and [:string {:grafir/exclude true}] [:fn string?]]]]]}
                    :types {:U {:malli/ref :domain/u}
                            :Query {:fields {:u {:type :U}}}}})]
    (is (= [:non-null :ID] (:type (schema/get-field compiled :U :id))))
    (is (nil? (schema/get-field compiled :U :token)))
    (is (nil? (schema/get-field compiled :U :andSecret)))
    (is (nil? (schema/get-field compiled :U :nested)))))


(deftest exclude-metadata-through-registry-ref
  (let [compiled (schema/compile-schema
                   {:malli/registry
                    {:domain/secret [:string {:grafir/exclude true}]
                     :domain/u [:map
                                [:id :gql/id]
                                [:token :domain/secret]
                                [:optToken [:maybe :domain/secret]]
                                [:refToken [:ref :domain/secret]]]}
                    :types {:U {:malli/ref :domain/u}
                            :Query {:fields {:u {:type :U}}}}})]
    (is (= [:non-null :ID] (:type (schema/get-field compiled :U :id))))
    (is (nil? (schema/get-field compiled :U :token)))
    (is (nil? (schema/get-field compiled :U :optToken)))
    (is (nil? (schema/get-field compiled :U :refToken)))))


(deftest malli-enum-collision-test
  (testing "allows identical Malli-generated enums across fields or matching explicit enum"
    (let [compiled (schema/compile-schema
                     {:auth-mode :permissive
                      :malli/registry {:domain/a [:map [:role [:enum {:gql/enum-name :SharedRole} :ADMIN :USER]]]
                                       :domain/b [:map [:role [:enum {:gql/enum-name :SharedRole} :ADMIN :USER]]]}
                      :types {:SharedRole {:kind :enum :values [:ADMIN :USER]}
                              :A {:malli/ref :domain/a}
                              :B {:malli/ref :domain/b}
                              :Query {:fields {:a {:type :A} :b {:type :B}}}}})]
      (is (= [:ADMIN :USER] (mapv :name (:values (schema/get-type compiled :SharedRole)))))))

  (testing "rejects Malli-generated enum colliding with another generated enum, explicit enum, or non-enum type"
    (doseq [bad-schema
            [{:auth-mode :permissive
              :malli/registry {:domain/a [:map
                                          [:r1 [:enum {:gql/enum-name :SharedRole} :ADMIN]]
                                          [:r2 [:enum {:gql/enum-name :SharedRole} :GUEST]]]}
              :types {:A {:malli/ref :domain/a}
                      :Query {:fields {:a {:type :A}}}}}
             {:auth-mode :permissive
              :malli/registry {:domain/a [:map [:role [:enum {:gql/enum-name :SharedRole} :ADMIN]]]
                               :domain/b [:map [:role [:enum {:gql/enum-name :SharedRole} :GUEST]]]}
              :types {:A {:malli/ref :domain/a}
                      :B {:malli/ref :domain/b}
                      :Query {:fields {:a {:type :A} :b {:type :B}}}}}
             {:auth-mode :permissive
              :malli/registry {:domain/u [:map [:status [:enum :ACTIVE :PENDING]]]}
              :types {:UserStatus {:kind :enum :values [:ACTIVE :DELETED]}
                      :User {:malli/ref :domain/u}
                      :Query {:fields {:u {:type :User}}}}}
             {:auth-mode :permissive
              :malli/registry {:domain/u [:map [:status [:enum :ACTIVE]]]}
              :types {:UserStatus {:kind :object :fields {:code {:type :String}}}
                      :User {:malli/ref :domain/u}
                      :Query {:fields {:u {:type :User}}}}}]]
      (try
        (schema/compile-schema bad-schema)
        (is false "Expected :malli-type-collision error")
        (catch clojure.lang.ExceptionInfo e
          (is (= :malli-type-collision (:grafir/error (ex-data e)))))))))
