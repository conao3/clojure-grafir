# Schema generics and typed business errors

Use generics in the `:type` of an EDN output field. Grafir expands each expression at schema compilation. GraphQL operations, introspection, and SDL export use the resulting concrete types, so clients can use ordinary fragments and GraphQL code generators.

| EDN type | Concrete type | GraphQL fields or members |
| --- | --- | --- |
| `[:edge :User]` | `UserEdge` | `node: User!`, `cursor: String!` |
| `[:connection :User]` | `UserConnection` | `edges: [UserEdge!]!`, `pageInfo: PageInfo!` |
| `[:page :User]` | `UserPage` | `items: [User!]!`, `totalCount: Int!` |
| `[:result :User [:Conflict :Invalid]]` | `UserOrConflictOrInvalidResult` | Union of `User`, `Conflict`, and `Invalid` |

`PageInfo` has `hasNextPage: Boolean!`, `hasPreviousPage: Boolean!`, `startCursor: String`, and `endCursor: String`. The resolver supplies the data, including cursors and counts. The normal schema `:default-list-max` bounds generated `edges` and `items` fields.

Generic arguments must name declared object types. A result requires at least one error type, and every union member must be distinct. The success name comes first in the generated name, followed by the alphabetically sorted error names, joined by `Or` and followed by `Result`. Repeated instantiations share their concrete types, including any dependencies. A collision with a declared GraphQL type or a different instantiation is a schema error. `:list` and `:non-null` can wrap generic expressions.

## Field-specific results

Use `:errors` on an output field whose success type is a single object. A `:non-null` wrapper on that success type becomes a `:non-null` wrapper on the generated result union. The union takes its name from the field with its initial letter capitalized and `Result` appended. Outside the query and mutation roots, Grafir prefixes this name with the parent type and an underscore. If the parent type is named `_`, an additional `Type` prefix keeps the generated name outside the reserved `__` namespace.

```clojure
(require '[grafir.core :as grafir])

(def schema
  (grafir/compile-schema
    {:types
     {:User {:fields {:id {:type [:non-null :ID]}}}
      :Conflict {:fields {:message {:type [:non-null :String]}}}
      :Query {:fields
              {:lookup {:type [:result :User [:Conflict]]
                        :resolve (fn [_ _ _] {:id "1"})}
               :users {:type [:connection :User]
                       :resolve (fn [_ _ _]
                                  {:edges [{:node {:id "1"} :cursor "c1"}]
                                   :pageInfo {:hasNextPage false :hasPreviousPage false
                                              :startCursor "c1" :endCursor "c1"}})}}}
      :Mutation {:fields
                 {:createUser {:type [:non-null :User]
                               :errors [:Conflict]
                               :auth :allow
                               :resolve (fn [_ _ _]
                                          (grafir/business-error
                                            :Conflict {:message "User already exists"}))}}}}}))

(assert (= {:data {:lookup {:__typename "User" :id "1"}
                   :users {:edges [{:node {:id "1"} :cursor "c1"}]
                           :pageInfo {:hasNextPage false}}}}
           (grafir/execute schema "{ lookup { __typename ... on User { id } }
                                     users { edges { node { id } cursor } pageInfo { hasNextPage } } }")))

(assert (= {:data {:createUser {:__typename "Conflict" :message "User already exists"}}}
           (grafir/execute schema "mutation {
                                     createUser { __typename ... on Conflict { message } }
                                   }")))
```

Return a plain map for a successful result. Use `grafir/business-error` with the declared error type and a payload map. Grafir includes selected business error fields in `data`. Returning a business error the field did not declare produces a masked execution error at that field's GraphQL path. Unexpected resolver exceptions follow the usual GraphQL execution error handling.

## Transaction rollback

Pass `{:rollback? true}` to `grafir/business-error` from a root mutation resolver to request rollback. With `:wrap-mutation`, Grafir resolves the error's selection set inside the transaction, then throws a rollback signal through the wrapper. Let the wrapper propagate the signal so its transaction can roll back. Grafir returns the shaped typed error after rollback if execution of the field and its selection set succeeded. A root mutation without a wrapper still returns the typed error. The application supplies any transaction wrapper.

```clojure
(defn duplicate-user
  [_ctx _args _parent]
  (grafir/business-error
    :Conflict {:message "User already exists"} {:rollback? true}))
```
