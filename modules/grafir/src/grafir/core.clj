(ns grafir.core
  "Public API facade for Grafir, a JVM Clojure GraphQL engine with
   inspectable EDN execution plans, fail-closed authorization, per-level
   batching, and Lean-verified response shaping."
  (:require
    [grafir.analysis :as analysis]
    [grafir.budget :as budget]
    [grafir.exec :as exec]
    [grafir.generics :as generics]
    [grafir.gql.sdl-printer :as sdl-printer]
    [grafir.http :as http]
    [grafir.plan :as plan]
    [grafir.report :as report]
    [grafir.review :as review]
    [grafir.schema.core :as schema-core]
    [grafir.schema.sdl :as schema-sdl]))


(defn compile-schema
  "Compiles and validates a native Clojure EDN schema definition."
  [schema-def]
  (schema-core/compile-schema schema-def))


(defn business-error
  "Return a declared typed business error as GraphQL data. On a root mutation,
   {:rollback? true} asks :wrap-mutation to roll back and preserve this result."
  ([type payload]
   (generics/business-error type payload))
  ([type payload opts]
   (generics/business-error type payload opts)))


(defn compile-sdl
  "Compiles a GraphQL SDL source string with optional Clojure bindings
   (:resolvers, :batch-resolvers, :auth, :scalars, :adapters, etc.)."
  ([sdl-source]
   (compile-sdl sdl-source {}))
  ([sdl-source bindings]
   (schema-sdl/compile-sdl sdl-source bindings)))


(defn print-sdl
  "Prints a compiled Grafir schema back to deterministic GraphQL SDL."
  [compiled-schema]
  (sdl-printer/print-schema compiled-schema))


(defn explain
  "Pure, deterministic, zero-I/O query planner returning an EDN Plan IR map."
  ([compiled-schema query]
   (plan/explain compiled-schema query))
  ([compiled-schema query opts]
   (plan/explain compiled-schema query opts)))


(defn plan-report
  "Builds a compact EDN review of an explain plan without executing it.
   Each public field has a response :path (:* for each list index), a
   :max-parents bound and the :null-at path for a field error ([] means
   null data). Mutation children also show :rollback-null-at if a transaction
   wrapper rolls back their root field. Steps appear only when planned.
   Omits arguments, SQL, policy expressions and request context."
  [plan]
  (report/plan-report plan))


(defn plan-diff
  "Compares two v1 explain plans offline and returns a compact EDN delta.
   Equivalent reports return {:changed? false}. Field identity uses the
   aliased response path and inherited abstract type conditions. Changes show
   before/after values and numeric cost and depth deltas. A scheduled field
   that loses batching is marked :batching-regression? true.
   Omits step IDs, arguments, SQL, policy expressions and request context."
  [before after]
  (report/plan-diff before after))


(defn budget-report
  "Check a plan against :response-nodes, :depth and :step-calls, or an
   analysis against :step-calls and :sql-statements. Supply a measured
   external request count as the third argument for :external-requests."
  ([input limits]
   (budget/budget-report input limits))
  ([analysis limits external-requests]
   (budget/budget-report analysis limits external-requests)))


(defn execute
  "Executes a GraphQL query string, parsed AST, trusted document entry, or
   pre-compiled Plan IR against compiled-schema. Set :error-locations? true
   to include source locations on execution errors."
  ([compiled-schema query]
   (exec/execute compiled-schema query))
  ([compiled-schema query opts]
   (exec/execute compiled-schema query opts)))


(defn analyze
  "Executes once, including mutations. Returns :response, :report (nil for
   planning failures), total :duration-ns and :steps in plan order. Supports
   the same inputs and options as execute, including :on-event."
  ([compiled-schema query]
   (analyze compiled-schema query nil))
  ([compiled-schema query opts]
   (analysis/analyze compiled-schema query opts)))


(defn trusted-store
  "Builds an immutable Trusted Documents store indexed by doc-id, the string
   form of each doc-id (:ns/op is \"ns/op\"), and SHA-256 hash. opts accepts
   :limits, the pre-plan limits used to parse and validate every document."
  ([compiled-schema docs-map]
   (plan/trusted-store compiled-schema docs-map))
  ([compiled-schema docs-map opts]
   (plan/trusted-store compiled-schema docs-map opts)))


(defn review-operations
  "Review every operation in a baseline trusted-store against a candidate
   schema. Supply :scenarios [{:label :guest :ctx {} :variables {}}] and
   an optional static :budget. No operation is executed."
  ([store candidate]
   (review/review-operations store candidate {}))
  ([store candidate opts]
   (review/review-operations store candidate opts)))


(defn ring-handler
  "Creates a Ring-compatible GraphQL-over-HTTP handler."
  [opts]
  (http/ring-handler opts))


(defn wrap-plan
  "Creates Ring middleware that computes and attaches :grafir/plan and
   :grafir/cost-bound to the request map before execution."
  ([schema]
   (http/wrap-plan schema))
  ([schema opts]
   (http/wrap-plan schema opts)))
