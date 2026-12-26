# Stage 1 evidence

Base `bb973fda890ecc9f9cf991b472de27b49ac54a1e`. Four findings await independent verification. See `audit.json` for paths and expected outcomes.

| ID | Evidence | Impact |
| --- | --- | --- |
| HTTP-1 | Both Ring dialects accepted a valid JSON prefix followed by garbage. | Malformed requests can run a resolver. |
| HTTP-2 | Numeric POST extensions reached execution in the default dialect. Apollo rejected them. | GraphQL-over-HTTP defines extensions as a map. The default GET parser already checks its shape. |
| LEX-1 | The scanner accepted a raw lone high surrogate but rejected its escaped spelling. | A JVM string can contain a code unit outside the GraphQL Unicode scalar domain. |
| PG-1 | Adjacent UUID assertions at lines 57 and 58 are identical. | Only the second assertion is redundant. |

## Reproduction on the test classpath

The valid body serves as a control. The final call should throw for the escaped surrogate.

~~~clojure
(require '[grafir.gql.lexer :as l] '[grafir.http :as h]
         '[grafir.http-request-bodies-test :as t])
(doseq [dialect [:grafir :apollo]
        s ["{\"query\":\"{ hello }\"}" "{\"query\":\"{ hello }\"} garbage" "{\"query\":\"{ hello }\",\"extensions\":3}"]]
 (prn dialect s ((h/ring-handler {:schema @#'t/test-schema :request-dialect dialect}) (#'t/post s))))
(l/tokenize (str (char 34) (char 55296) (char 34)))
(l/tokenize "\"\\uD800\"")
~~~

## Scope and exclusions

The API inventory records the 67 public vars and arglists or value markers from the five stable namespaces in AGENTS.md. Both API snapshot suites ran in the baseline. Review included HTTP parsing, planning, lexical scanning, coercion and adapter conversion. Scanning private functions for names occurring only once in their file yielded no deletion recommendation.

Reviewed adjacent duplicate assertions, constant checks and collection predicates. The repeated requests at http_test.clj lines 278 and 279 consume different timeout budgets. No vacuous test was established. All six Thread/sleep sites exercise deadlines, statement timeouts or interruption. The five-second resolver in exec_hardening_test.clj is the interruption target. No sleep removals proposed.
