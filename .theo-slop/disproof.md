# Stage 2 independent disproof

Auditor commit `c3c64bec6f303f55f091295e10a99ce247536e6b` on base `bb973fda890ecc9f9cf991b472de27b49ac54a1e`.

All eight audit.json findings survived. Five concern input handling, two identify redundant test cases and one identifies a false positive in a test. The separate performance, CI and sleep decisions below are outside that count.

## Verification

I used OpenJDK 21.0.13, Clojure 1.12.0 and data.json 2.5.2. I probed parse-graphql-request and the wire functions directly, tracing their Ring callers at http.clj:219-221,336. I did not rerun full Ring execution or PostgreSQL. The lexer and parser suites passed 11 tests and 153 assertions. The recorded baseline covers 287 tests. This environment lacks Nix, so make check stopped at its first command.

Preserve all 67 inventory entries and downstream call shapes, including the HTTP arities pinned by api_test.clj:76-77. No implementation, snapshot, workflow or actions.lock edits are needed for this report. Paths below are relative to the core source or test namespace unless qualified.

## Findings

### HTTP-1 Trailing JSON input (survived)

`http/request.clj:186-194,330,454`

Both dialects returned the hello query for a JSON object followed by garbage or a second object. Truncation produced 400 and trailing space plus newline passed. RFC 8259 section 2 allows only whitespace around one value. Require full consumption by the built-in reader. Preserve the :read-json hook, predecoded bodies and application/graphql.

### HTTP-2 Invalid extensions (survived)

`http/request.clj:226-227,290,332,397`

The default POST parser silently discarded extensions = 3. Apollo returned 400 and default GET checks map shape. Both POST paths accepted omission, null and {}. GraphQL over HTTP defines extensions as a map. Reject supplied non-null non-maps before normalization, retaining string and keyword keys, batch handling and APQ.

### PG-1 Repeated UUID assertion (survived)

`grafir-pg/test/grafir/pg/exec_test.clj:55-61`

Lines 57 and 58 are identical. pg/exec.clj:201-209,289 delegates to types/decode-value, whose UUID conversion calls UUID/fromString with no changing state (pg/types.clj:264,512). Only the second string assertion is redundant. Retain object, invalid, integer and deduplication cases.

### G1 Raw isolated surrogates (survived)

`gql/lexer.clj:308-339`

Raw quoted units 55296 and 56320 each survived alone. Escaped equivalents raised :syntax and the raw pair round-tripped. REQ-n6kf2 requires GraphQL scalar source characters. Reject isolated units with an accurate syntax location and preserve valid pairs. The parser shares this tokenizer across entry points (gql/parser.clj:965,1010,1024).

### G2 Quoted Accept delimiters (survived)

`http/wire.clj:34-45,83-96`

With application/json;note="abc, application/graphql-response+json, xyz" the explicit default list selected :graphql-response+json, even with an escaped quote before the first comma. Only the unquoted two-range control actually offers both. A quoted a;q=0;b also suppressed JSON. Respect quoted pairs and delimiters per RFC 9110 sections 5.6.4 and 12.5.1. Preserve specificity, q weights, preference and both fallback policies.

### G3 Malformed media tokens (survived)

`http/wire.clj:35-38`

Splitting once retained invalid/type/extra alongside text/plain. A space inside the type also passed. Neither is valid token syntax. Although the extra slash cannot match a supported response, grafir.http/parse-accept explicitly promises to skip malformed ranges (http.clj:63-67). Preserve valid neighboring ranges, wildcards, plus signs and output keys.

### T1 Four duplicate negative cases (survived)

`gql/parser_test.clj:58-65 and gql/lexer_test.clj:10-18,37-47`

Both loops directly tokenize the same quoted `\uDC00`, `\u{}`, `\u{110000}` and `\u{D800}`. The lexer helper returns a map only for ExceptionInfo with :syntax, so it already enforces both parser-loop assertions. Remove only those four parser-loop inputs. Keep `\u123`, `\uD800`, `\x` and all valid and location checks.

### T2 Timeout test can pass before the resolver runs (survived)

`exec_hardening_test.clj:606-660`

exec.clj:213 checks the deadline before planning. Early expiry satisfies all three assertions. The serial loop in exec/mutation.clj:178-209 only visits selected fields, and the timeout query omits second. The cancellation trace belongs to another atom. This is a test defect only. Select both fields and require [:first] with the response checks. Account for scheduling before the first call when arranging the deadline. Preserve the 80 ms victim sleep.

## Supplementary decisions

### Digest formatting (survived)

On CPU 2 with a 512 MiB heap I evaluated the original plan.clj:35-43 definition and the 10wh.md HexFormat alternative in memory. All 4096 outputs matched. After five warmups the median of 12 paired batch ratios was 49.31x and the third smallest was 28.74x. Keep the public helper, UTF-8, SHA-256 and lowercase output for trusted-store lookup (plan.clj:986) and APQ (http/documents.clj:136). Only formatting changes qualify. No request-level estimate.

### Lexer casts (disproved)

The full in-memory variant matched the five Stage 1 token streams and a short query. Alternating AB and BA after four warmups for 14 pairs on CPU 2 gave median A/B of 1.673x for 200 calls on 64009 padded bytes but 0.928x for 20000 calls on query GetUser { user(id: 42) { id name } }. Reject general adoption. Stage 1 also measured just 1.025x for the three-site variant.

### Full check duplication (survived)

Both workflows invoke make check. Makefile:6-14,50-58 and scripts/run-pg-tests.sh:33 select PG twice. I counted 40 unit and 28 integration declarations. tests.edn and deps.edn:4-20 confirm :test-pg includes both. Omit only the earlier PG focus during full checks. Keep standalone checks, core isolation and the final PG suite. Stage 1 paired savings were positive in all four trials (median 1.328 s). Only duplicate work was independently verified here.

### Combined adapter run (vetoed)

The single combined timing covers the same duplication. The :test alias adds SQLite and DynamoDB dependencies absent from :test-pg, so equal test names cannot establish equivalent dependency isolation. Do not combine or add savings.

### Victim-Sleep Veto (vetoed)

Protect all six sleeps. exec_hardening_test.clj:584 is interrupted after a promise signals readiness and :615 triggers a wrapped timeout. exec_test.clj:146 crosses 15 ms. http_test.clj:409,412 exercise exhausted and partial budgets. features_pg_test.clj:601 reduces the remaining statement budget for SQLSTATE 57014. No shortening or removal.
