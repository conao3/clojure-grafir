# Errors

Grafir raises two families of errors:

- **GraphQL errors** reach clients in `errors[]` with an `extensions.code`.
- **Setup errors** are thrown while a schema, trusted store, adapter, or handler is built. They are `ex-info` values tagged with a `:grafir/error` keyword and never reach clients.

Any other exception is masked: clients receive `Internal server error` with `INTERNAL_SERVER_ERROR`, and the original exception goes to `:on-error`.

## Raise a public error

Throw an `ex-info` with `:grafir/public? true` to keep its message and extensions:

```clojure
(throw (ex-info "Score is locked"
                {:grafir/public? true
                 :extensions {:code "SCORE_LOCKED"}}))
```

Use [typed business errors](generics.md) when clients should select error fields in the schema. Set `:deny-code` on a field to replace `UNAUTHENTICATED` and `FORBIDDEN`.

## Error codes

| `extensions.code` | Occurs when | Notes |
|---|---|---|
| `BAD_REQUEST` | CSRF prevention, `Accept` negotiation, or the Apollo dialect rejects the HTTP request | HTTP 400, 405, 406, or 415 |
| `BAD_USER_INPUT` | A variable, argument, cursor, filter, or sort value is invalid | `extensions.argumentPath`, `extensions.problems` |
| `BATCH_LIMIT_EXCEEDED` | An HTTP batch has more operations than `:max-batch-size` | HTTP 400 |
| `BUDGET_EXCEEDED` | The planned work exceeds `:budget` | `extensions.violations`, HTTP 400 |
| `CANCELLED` | The executing thread was interrupted | |
| `COST_LIMIT_EXCEEDED` | The static cost bound exceeds `:max-cost` | `extensions.costBound`, `extensions.maxCost` |
| `FORBIDDEN` | The principal is not authorized | |
| `GRAPHQL_PARSE_FAILED` | The document has a syntax error | |
| `GRAPHQL_VALIDATION_FAILED` | The document is invalid for the schema or exceeds a `:limits` bound | |
| `INTERNAL_SERVER_ERROR` | An unexpected exception was masked, or a persisted query request broke the APQ protocol | HTTP 500, or 400 for APQ |
| `INTROSPECTION_DISABLED` | The schema has `:introspection? false` | |
| `LIST_LIMIT_EXCEEDED` | A list result has more items than `:list-max` | `extensions.count`, `extensions.max` |
| `METHOD_NOT_ALLOWED` | The HTTP method cannot run the operation | HTTP 405 |
| `OPERATION_RESOLUTION_FAILURE` | The operation name does not select one operation | |
| `PAYLOAD_TOO_LARGE` | The HTTP body exceeds `:max-body-bytes` | HTTP 413 |
| `PERSISTED_QUERY_NOT_FOUND` | The APQ hash is not registered and no query was sent | HTTP 200 with `:apq` |
| `PLAN_CTX_MISMATCH` | A Plan IR without a recorded source was planned for another `ctx` | |
| `PLAN_INPUT_MISMATCH` | A Plan IR without a recorded source was planned for other variables or another operation name | |
| `TIMEOUT` | The request deadline passed | |
| `UNAUTHENTICATED` | Authorization was denied and `ctx` has no principal | |
| `UNSUPPORTED_MEDIA_TYPE` | The request `Content-Type` is not supported | HTTP 415 |
| `UNTRUSTED_DOCUMENT` | The document is not in the trusted store | |

A validation error for a disabled introspection field carries `extensions.validationErrorCode` `INTROSPECTION_DISABLED` next to `GRAPHQL_VALIDATION_FAILED`. The [HTTP guide](http.md) describes how codes map to HTTP statuses.

## Setup errors

Read `(:grafir/error (ex-data e))` to identify a setup error. The message names the type, field, or option to fix.

| Source | `:grafir/error` |
|---|---|
| Schema | `:duplicate-enum-value`, `:incompatible-interface-arg-type`, `:incompatible-interface-field-type`, `:input-object-cycle`, `:interface-cycle`, `:invalid-adapter`, `:invalid-auth-mode`, `:invalid-deny-code`, `:invalid-directive`, `:invalid-enum`, `:invalid-enum-value`, `:invalid-enum-values`, `:invalid-extra-interface-arg`, `:invalid-graphql-name`, `:invalid-interface-impl`, `:invalid-list-max`, `:invalid-malli-schema`, `:invalid-on-deny`, `:invalid-one-of`, `:invalid-one-of-field`, `:invalid-policy-name`, `:invalid-root-type`, `:invalid-scalar`, `:invalid-schema`, `:invalid-type-expr`, `:invalid-type-kind`, `:invalid-union`, `:invalid-union-member`, `:malli-type-collision`, `:mask-on-non-null`, `:missing-auth`, `:missing-interface-arg`, `:missing-interface-field`, `:missing-transitive-interface`, `:reserved-graphql-name`, `:unbound-root-field`, `:unknown-type` |
| SDL and bindings | `:duplicate-directive`, `:duplicate-directive-arg`, `:duplicate-enum-value`, `:duplicate-field`, `:duplicate-input-value`, `:duplicate-object-field`, `:duplicate-operation-type`, `:duplicate-schema-definition`, `:duplicate-type`, `:invalid-binding`, `:invalid-bindings`, `:invalid-directive-arg`, `:invalid-sdl-source`, `:invalid-sdl-value`, `:mismatched-extension-kind`, `:unbound-root-field`, `:unknown-binding-target`, `:unknown-extended-type`, `:unsupported-operation`, `:unsupported-sdl-definition` |
| Malli | `:conflicting-malli-expose-exclude`, `:empty-malli-object`, `:invalid-malli-enum`, `:invalid-malli-exclude`, `:invalid-malli-expose`, `:invalid-malli-registry`, `:malli-excluded-field`, `:malli-field-not-found`, `:malli-not-a-map`, `:malli-ref-not-found`, `:malli-type-collision`, `:unmappable-malli-type` |
| Schema generics | `:generic-type-collision`, `:invalid-business-error`, `:invalid-schema-generic`, `:undeclared-business-error`, `:undeclared-result-type` |
| Authorization rules | `:cyclic-auth-policy`, `:invalid-auth-rule`, `:legacy-fn-auth-rule`, `:unknown-auth-policy` |
| Adapter registration | `:invalid-adapter`, `:unknown-adapter` |
| Trusted store and handler options | `:duplicate-trusted-document-id`, `:invalid-option` |
| PostgreSQL fields and types | `:empty-columns`, `:invalid-auth-rule`, `:invalid-column-spec`, `:invalid-connection-type`, `:invalid-filter-op`, `:invalid-filter-spec`, `:invalid-input-limit`, `:invalid-join-spec`, `:invalid-limit`, `:invalid-max-offset`, `:invalid-pagination-mode`, `:invalid-pg-args`, `:invalid-pg-columns`, `:invalid-pg-value`, `:invalid-search-opt-in`, `:invalid-sort-spec`, `:invalid-sql-ident`, `:invalid-timeout`, `:invalid-type-mapper`, `:mask-on-non-null`, `:missing-cursor-column-type`, `:missing-datasource`, `:missing-parent-key-type`, `:missing-relation-spec`, `:non-sql-auth-predicate`, `:unknown-auth-field`, `:unknown-pg-type`, `:unmapped-pg-arg`, `:unsupported-step-kind` |

Request-time errors that carry the same keyword:

| `:grafir/error` | Public | Occurs when |
|---|---|---|
| `:masked-column-in-filter`, `:masked-column-in-sort`, `:masked-column-in-cursor` | yes | The argument reads a column the request may not see |
| `:invalid-filter`, `:invalid-sort`, `:invalid-cursor`, `:invalid-argument`, `:invalid-limit`, `:invalid-offset`, `:offset-limit-exceeded`, `:pagination-mode-violation` | yes, `BAD_USER_INPUT` | The argument value is invalid |
| `:introspection-disabled`, `:introspection-unauthorized` | yes, `INTROSPECTION_DISABLED` or `FORBIDDEN` | The request may not introspect the schema |
| `:db-error` | no | PostgreSQL failed; ex-data has `:sql-state` and the cause is the `SQLException` |
