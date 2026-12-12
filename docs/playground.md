# Grafir Playground

Run the playground from the repository root with the Clojure CLI and JDK 25.

```sh
clojure -M playground/server.clj
```

Open [the local playground](http://127.0.0.1:8765/) in your browser. With the Nix development shell, use `nix develop -c clojure -M playground/server.clj`. Pass a port after the script path if the default is in use. Use port `0` to let the server choose a free port and print the URL.

## Explore the leaderboard

Edit the GraphQL query and select **Run query**, or press **Ctrl+Enter** or **⌘+Enter**. The example menu loads and runs the selected query. Changing an execution option reruns the editor contents.

The schema exposes `players(league: String!, limit: Int): [Player]`. The sample leagues are `"summit"` and `"coast"`. Each player has `id: ID!`, `name: String!`, `score: Int`, and `privateNote: String`. Supply variable values through GraphQL defaults in the operation.

- **Batch scores** switches between one resolver call per player and one batch for the selected players. Compare the measured score loader calls while keeping the Summit query unchanged.
- **Non-Null score** changes the score field to `Int!`. Noor in the Summit league has no score. The response becomes `null` at that player, and the error points to `["players", 2, "score"]`.
- **Staff access** grants the demo viewer access to every private note. With staff access off, the viewer sees their own note (Aria in the Summit league), and Grafir silently masks the other notes.

The execution plan combines Grafir's static report with resolver measurements from `grafir.core/analyze`. The response panel shows the actual execution result. The PostgreSQL panel compiles the query with `grafir.core/explain` against a table-backed version of the schema. It shows generated SQL and ordered bind values without opening a database connection. The score batching toggle changes the in-memory plan and leaves the SQL preview unchanged.

## Local server limits

The server binds to IPv4 loopback, checks the request host and browser origin, and serves its assets locally. Its query endpoint accepts UTF-8 GraphQL POST bodies up to 8 KiB. Grafir also applies limits on tokens, depth, aliases, validation errors, execution cost, and time. All queries use fixed in-memory data and request-local demo permissions.
