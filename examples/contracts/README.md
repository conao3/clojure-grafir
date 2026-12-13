# One player model for Clantic, Grafir, and cljsound

An upstream scoreboard sends a player's score as the string `"41"` alongside a private contact address. The mobile client expects an integer and must have no way to select the address. The [model](src/leaderboard/player.clj) and [server](src/leaderboard/board.clj) reuse a single schema across three boundaries:

1. **Clantic** compiles the plain Clojure map once. Its decoder drops extra keys, fills in `0` when a score is missing, checks GraphQL's 32-bit integer range, and reports a path and code on invalid input. The resolver turns failures into a declared `InvalidPlayer` union variant carrying a public error code and nothing else.
2. **Grafir** imports the decoder's output schema through `:malli/registry`. Listing `:expose` restricts `Player` to three public fields, so adding a new domain field keeps it private until you publish it. Because the decoder supplies a default for `score`, Grafir compiles `score` as Non-Null while `nickname` stays nullable.
3. **cljsound** analyzes a separate preview resolver that calls Clantic's throwing `validate` API. It infers the validated return map from the literal model in the same file and flags a misspelled key passed to `inc` at development time. That static check assumes validation succeeded; runtime validation still guards live upstream payloads.

## Run the contract

From the Grafir repository root with Git, JDK 25, and the Clojure CLI installed, run `make check-contracts`. The example pins [Clantic](https://github.com/conao3/clojure-clantic/commit/8888d53a355ab307cb7e3221f53bcba66c0ecf15) while loading Grafir from the local checkout; neither library needs a production dependency on the other. The suite tests valid, missing, out-of-range, and malformed scores, checks the printed SDL, and verifies that selecting `contact` fails validation.

```edn
{:data {:player {:__typename "Player" :name "Ada" :score 41 :nickname nil}}}
{:data {:player {:__typename "InvalidPlayer" :code "invalid-value"}}}
```

You can also run the strict operation review against this fixture without invoking resolvers:

```sh
cd examples/contracts
clojure -X grafir.review/check! :store leaderboard.board/store :candidate leaderboard.board/schema
```

Pass `:budget '{:step-calls 0}'` to trigger an over-budget failure. For a real migration check, put the deployed store and candidate schema in separate vars.

## Check keys at development time

With a [cljsound](https://github.com/conao3/rust-cljsound) binary that supports Clantic, run `make check-cljsound` from the Grafir root (set `CLJSOUND=/absolute/path/to/cljsound` to pick a local build). The script checks both the real resolver and a temporary copy containing `(:scroe value)`, confirming that only the typo triggers a definite type error.

Each tool enforces a distinct boundary. Your application still validates upstream payloads, authorizes requests, and decides which error codes are safe to expose. Custom Clantic predicates execute inside the decoder, while the exported Malli form describes the underlying data shape.
