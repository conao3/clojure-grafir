# Measuring Grafir execution

How much work remains once you have a plan? Run this from the repository root.

```sh
nix develop -c make bench
```

[The benchmark](../bench/execute.clj) checks both paths against the same expected response before timing them. It creates the schema once, keeps rows in memory and resolves rank with one batch loader. One row exercises the fixed overhead of a request. A hundred rows put more weight on field dispatch and response shaping.

- **Preplanned** passes a plan from `explain` to `execute` with the same context.
- **End-to-end** passes GraphQL text to `execute`, including parsing, validation and planning.

Both paths run resolvers and pass through the generated Lean kernel. The measurements exclude HTTP, JSON encoding, databases and network calls. The driver uses one thread, 500 warm-up requests and 1,000 timed requests per case. Each percentile is the nearest rank of elapsed wall-clock time measured with `System/nanoTime`.

## A local comparison

This table reports the median of each percentile across three fresh JVMs per revision, in microseconds. The baseline is [162d7f4](https://github.com/conao3/clojure-grafir/commit/162d7f426da17e8db8bff9937277f50944f5aa75). The other column uses the executor that reuses field definitions per selection and concrete type, keeps batch results grouped and builds kernel inputs in local buffers. Both ran the same benchmark script and dependencies, on Linux with JDK 25.0.5.1, Clojure 1.12.7 and a fixed 512 MiB heap. The middle pair ran in reverse order.

| Path | Rows | Baseline p50 / p95 / p99 | Updated p50 / p95 / p99 |
|---|---:|---:|---:|
| Preplanned | 1 | 217 / 348 / 479 | 216 / 320 / 481 |
| End-to-end | 1 | 402 / 496 / 613 | 390 / 492 / 649 |
| Preplanned | 100 | 4,113 / 4,423 / 6,179 | 3,066 / 3,252 / 4,420 |
| End-to-end | 100 | 3,923 / 4,507 / 5,057 | 3,344 / 3,792 / 4,715 |

The clearest difference was on the larger response. The three end-to-end medians for 100 rows were 3,923, 3,841 and 4,405 µs for the baseline and 3,331, 3,344 and 3,726 µs for the updated executor. The machine was shared. In the last updated run the 100-row end-to-end p99 reached 10,159 µs. The small-request tail and differences between separately warmed cases are especially sensitive to scheduling and JIT compilation.

For a deployment decision, measure your own traffic mix, concurrency and backing services. Pair the [plan review](plan-review.md) with counters around real queries. A plan's cost bound measures shaped nodes and a loader can issue more than one query.

## Grafir and Lacinia on the same query

Run `nix develop -c make compare` to compare Grafir with Lacinia 1.3.0. The [comparison driver](../bench/compare.clj) compiles each schema once. Both engines receive the same GraphQL text for every call, with identical in-memory rows, map-backed fields and a per-parent rank resolver. Each engine must match the same full response before measurement. The benchmark excludes database calls, network traffic, JSON and HTTP. It measures neither the benefit of a batch loader nor throughput under concurrent clients.

One driver thread alternates which engine goes first on every pair of requests. Each case gets 500 warm-ups and 1,000 timed calls per engine. The table reports p50 / p95 / p99 wall time in microseconds across three separate JVM launches on a shared Linux host with JDK 25.0.5.1, Clojure 1.12.7 and a 512 MiB fixed heap.

| Launch | Rows | Grafir | Lacinia |
|---:|---:|---:|---:|
| 1 | 1 | 559 / 746 / 1,513 | 576 / 1,896 / 3,401 |
| 1 | 100 | 3,748 / 5,412 / 8,068 | 1,200 / 3,296 / 7,326 |
| 2 | 1 | 666 / 1,823 / 5,930 | 1,841 / 7,090 / 13,331 |
| 2 | 100 | 7,499 / 25,095 / 40,221 | 3,128 / 12,836 / 21,283 |
| 3 | 1 | 677 / 3,925 / 9,813 | 2,684 / 11,019 / 18,819 |
| 3 | 100 | 11,253 / 39,050 / 57,290 | 4,428 / 18,048 / 31,943 |

Lacinia completed the 100-row query faster at the median in all three runs. The one-row medians were close in the first run. Other builds were running on this machine and timing varied substantially between launches. Reproduce on an idle host with a representative query mix before drawing conclusions about a deployment.
