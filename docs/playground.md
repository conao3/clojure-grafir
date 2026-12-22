# Grafir Playground

Run the local playground from the repository root with the Clojure CLI and JDK 25:

```sh
clojure -M playground/server.clj
```

Open [the local playground](http://127.0.0.1:8765/) in your browser. Inside the Nix development shell, run `nix develop -c clojure -M playground/server.clj`. Pass a port number after the script path if `8765` is busy, or pass `0` to let the server pick a free port and print the URL.

![grafir Playground running SummitLeaderboard](assets/playground.png)

## Explore the leaderboard

Edit the GraphQL query and select **Run query**, or press **Ctrl+Enter** or **⌘+Enter**. Picking an item from the example menu loads and runs that query, and toggling any execution option reruns the current editor text. The selected `example` and `batch`, `nonNull`, and `staff` toggles stay synchronized with the page URL query string so reloading or sharing a local link restores the same preset and options (invalid parameters fall back to the defaults).

The demo schema exposes `players(league: String!, limit: Int): [Player]` over two sample leagues, `"summit"` and `"coast"`. Each player carries `id: ID!`, `name: String!`, `score: Int`, and `privateNote: String`. Supply variable values as GraphQL operation defaults.

- **Batch scores** switches between one resolver call per player and one batched call for all selected players. Watch the measured score loader count drop while the Summit query stays unchanged.
- **Non-Null score** changes `score` to `Int!`. Noor in the Summit league has no score, so Grafir nulls that player entry and records an error at `["players", 2, "score"]`.
- **Staff access** grants the demo viewer permission to read all private notes. With staff access off, the viewer sees their own note (Aria in the Summit league), and Grafir masks the rest with `null` and zero errors.

The execution plan panel combines Grafir's static report with runtime resolver counts from `grafir.core/analyze`. The response panel prints the JSON output, while the PostgreSQL panel compiles the same query through `grafir.core/explain` against a table-backed schema to show the generated SQL and ordered bind values without opening a database connection. Toggling **Batch scores** changes the in-memory plan and leaves the SQL preview untouched.

## Local server limits

The server binds to IPv4 loopback, checks the request host and browser origin, and serves its static assets from disk. The query endpoint accepts UTF-8 GraphQL `POST` bodies up to 8 KiB, while Grafir enforces token, depth, alias, validation-error, cost, and time limits. Queries run against fixed in-memory fixtures with request-local demo permissions.
