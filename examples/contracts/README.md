# One player model for Clantic, Grafir and cljsound

An upstream scoreboard sends a score as the string `"41"` and includes a
private contact address. The mobile client needs an integer and must never
be able to select the address. The [model](src/leaderboard/player.clj) and
[server](src/leaderboard/board.clj) use the same schema in three places.

1. Clantic compiles the plain map once. Its decoder drops extra keys and
   supplies zero for an omitted score. An invalid score produces a path
   and code. The resolver returns a declared `InvalidPlayer` variant
   containing only a public code. It also checks GraphQL's 32-bit range.
2. Grafir reads the decoder's successful output through `:malli/registry`.
   `:expose` limits `Player` to three fields. A newly added domain field
   stays private unless the schema author publishes it. The decoder's
   default makes `score` required, while `nickname` can be null.
3. The separate preview resolver uses Clantic's throwing `validate` API.
   cljsound infers the successful return shape from the literal model in
   the same file. Reading an absent key and passing it to `inc` produces
   a diagnostic. This assumes validation succeeded. A static check cannot
   predict the next row from an upstream service.

## Run the contract

From the Grafir root with Git, JDK 25 and the Clojure CLI, run
`make check-contracts`. The sample pins [Clantic](https://github.com/conao3/clojure-clantic/commit/8888d53a355ab307cb7e3221f53bcba66c0ecf15)
and uses Grafir from this checkout. Neither package needs a production
dependency on the other. The checks execute valid, missing, out-of-range and
malformed scores, inspect the exported SDL and try to select `contact`.

```edn
{:data {:player {:__typename "Player" :name "Ada" :score 41 :nickname nil}}}
{:data {:player {:__typename "InvalidPlayer" :code "invalid-value"}}}
```

Run the strict operation check on that fixture without executing a resolver.

```sh
cd examples/contracts
clojure -X grafir.review/check! :store leaderboard.board/store :candidate leaderboard.board/schema
```

Add `:budget '{:step-calls 0}'` to see an over-budget failure. To test a
real migration, put the deployed store and candidate in separate vars.

## Check the key at development time

Use a [cljsound](https://github.com/conao3/rust-cljsound) build with Clantic
support. From the Grafir root run `make check-cljsound`. To select a local
build, pass `CLJSOUND=/absolute/path/to/cljsound`. The test checks the real
resolver and a temporary copy with `(:scroe value)`. Only the latter should
produce a definite type error.

The three checks cover different boundaries. Callers must still validate
upstream values, authorize requests and decide which error codes are safe
to expose. Custom Clantic predicates run in the decoder. The exported
Malli form describes their underlying structure.
