# Measuring grafir execution

These benchmarks measure in-memory GraphQL execution without database calls, network I/O, JSON encoding, or HTTP handling. One experiment compares grafir with Lacinia, and the other compares two grafir revisions. Every speed ratio divides the reference's median latency by grafir's. **Higher is better** for grafir, and `1.00` denotes parity.

## Revision 5a6823b measurements

Revision [5a6823b](https://github.com/conao3/clojure-grafir/tree/5a6823b357d9f28e6d77949a9c8ed7e5a35f28ab) runs a batched 100-row query in **2.86 ms at p50**, compared with **3.04 ms** for [0.3.0](https://github.com/conao3/clojure-grafir/tree/004097f8c51371cfbb0b156e4802bd42575a4404). Lacinia 1.3.0 is faster on 100 rows when each player has its own resolver call.

Each bar block represents about `0.10`. The [36 observations](performance-5a6823b.csv) record p50, p95, and p99 for each case and launch.

### grafir and Lacinia on the same query

Both engines call one rank resolver per player.

| Rows | p50 speed | p95 speed | p99 speed | p50 speed vs Lacinia |
|---:|---:|---:|---:|:---|
| 1 | 1.12 | 1.25 | 2.16 | `███████████` |
| 100 | 0.56 | 0.59 | 0.74 | `██████` |

### Revision 5a6823b and 0.3.0 with batched reads

Both revisions call one batch loader for all players.

| Path | Rows | p50 speed | p95 speed | p99 speed | p50 speed vs 0.3.0 |
|---|---:|---:|---:|---:|:---|
| Preplanned | 1 | 2.04 | 1.25 | 1.21 | `████████████████████` |
| Preplanned | 100 | 1.32 | 1.61 | 1.21 | `█████████████` |
| End-to-end | 1 | 0.98 | 1.01 | 1.13 | `██████████` |
| End-to-end | 100 | 1.06 | 1.59 | 1.36 | `███████████` |

### Latencies

Each cell is the median of three JVM launches in microseconds, with the reference first and `5a6823b` second.

| Reference | Path | Rows | p50 (µs) | p95 (µs) | p99 (µs) |
|---|---|---:|---:|---:|---:|
| Lacinia 1.3.0 | query | 1 | 702.1 → 625.8 | 1,103.7 → 885.7 | 3,041.8 → 1,411.5 |
| Lacinia 1.3.0 | query | 100 | 1,624.4 → 2,899.4 | 2,115.2 → 3,572.6 | 3,784.2 → 5,121.6 |
| 0.3.0 | preplanned | 1 | 291.9 → 143.4 | 468.4 → 373.5 | 628.2 → 519.0 |
| 0.3.0 | preplanned | 100 | 3,389.8 → 2,568.8 | 5,144.9 → 3,193.7 | 6,277.0 → 5,173.0 |
| 0.3.0 | end-to-end | 1 | 424.5 → 431.5 | 675.5 → 667.6 | 926.3 → 820.6 |
| 0.3.0 | end-to-end | 100 | 3,039.3 → 2,857.4 | 5,625.0 → 3,537.7 | 6,687.3 → 4,903.5 |

Launches vary: the three 0.3.0 launches measured 4,746.5, 3,039.3, and 2,993.5 µs at p50 for 100 rows end-to-end.

The revision specializes the [conversion into and out of the generated shaper](architecture.md#shaper-conversion-on-the-jvm). In a JFR profile of the per-player workload with 100 rows on the preceding code, `kernel/shape-result` appeared in 70.9% of 1,307 execution samples.

### Environment

- **Host:** Claude Code on the web Linux x86-64 VM on 2026-12-12 UTC (four logical CPUs, Intel Xeon 2.10 GHz, 15 GiB RAM, no swap). The one-minute load moved from 0.12 to 1.68 during the runs.
- **Runtime:** Clojure 1.12.8, CLI 1.12.8.1686, Temurin 25.0.5.1+2, fixed 512 MiB heap, dependencies preloaded, nine JVMs executed one after another.
- **Reproduction:** run the [commands below](#reproduce) from `5a6823b` with `004097f8c51371cfbb0b156e4802bd42575a4404` as the baseline.

## Release 0.3.0 measurements

On a Claude Code on the web VM, grafir 0.3.0 posted shorter median latency than Lacinia 1.3.0 on a one-row query and longer median latency on 100 rows across all three launches. The [36 observations](performance-0.3.0.csv) record p50, p95, and p99 in microseconds for each case and launch.

### grafir and Lacinia on the same query

The [comparison driver](../bench/compare.clj) compiles each schema once, feeds both engines the same GraphQL text, in-memory rows, map-backed fields, and per-parent rank resolver, and alternates which engine runs first in each pair. Each measurement covers parsing, validation, planning (for grafir), resolution, and response shaping.

The median p50 across three launches was **579.0 µs for grafir and 616.8 µs for Lacinia** at one row, and **3,514.5 µs for grafir and 1,385.4 µs for Lacinia** at 100 rows. These numbers isolate in-memory execution overhead without database calls, network I/O, JSON encoding, or HTTP handling.

| Rows | p50 speed | p95 speed | p99 speed | p50 speed vs Lacinia |
|---:|---:|---:|---:|:---|
| 1 | 1.07 | 1.23 | 2.59 | `███████████` |
| 100 | 0.39 | 0.33 | 0.46 | `████` |

### Two grafir revisions with batched reads

The [execution driver](../bench/execute.clj) switches to a single batch loader for ranks, making it a distinct experiment from the engine comparison. **Preplanned** hands an existing plan to `execute` with the same context, while **End-to-end** starts from GraphQL text. Both paths invoke resolvers and run the generated Lean kernel.

Against baseline [162d7f4](https://github.com/conao3/clojure-grafir/commit/162d7f426da17e8db8bff9937277f50944f5aa75), end-to-end 100-row p50 dropped from 3,061.7 µs to 2,508.4 µs (-18.1%). Preplanned 100-row numbers varied between launches: in the second pair, grafir 0.3.0 measured 3,301.9 µs at p50 against 3,017.7 µs for the baseline.

| Path | Rows | p50 speed | p95 speed | p99 speed | p50 speed vs 162d7f4 |
|---|---:|---:|---:|---:|:---|
| Preplanned | 1 | 2.11 | 1.82 | 1.80 | `█████████████████████` |
| Preplanned | 100 | 1.23 | 1.23 | 1.16 | `████████████` |
| End-to-end | 1 | 1.39 | 1.12 | 1.13 | `██████████████` |
| End-to-end | 100 | 1.22 | 1.21 | 1.20 | `████████████` |

### Environment and method

- **Host:** One Claude Code on the web Linux x86-64 VM on 2026-12-12 UTC (four logical CPUs, Intel Xeon 2.30 GHz, 15 GiB RAM, no swap; 1/5/15-minute load averages moved from 0.16/0.04/0.01 before the runs to 1.76/0.80/0.30 after).
- **Runtime:** [grafir v0.3.0](https://github.com/conao3/clojure-grafir/tree/004097f8c51371cfbb0b156e4802bd42575a4404), Temurin 25.0.5.1+2, Clojure CLI 1.12.8.1686, Clojure 1.12.8, fixed 512 MiB heap, dependencies preloaded, all nine JVMs executed one after another with no concurrent builds.
- **Measurement:** Each driver verifies full response equality before timing. A single thread runs 500 warm-ups and 1,000 timed calls per case and engine using `System/nanoTime` and nearest-rank percentiles. Summaries take the median of each percentile across three JVMs before computing ratios. The CSV labels `0.3.0` as `grafir` in both experiments.
- **Classpath isolation:** The revision comparison uses the release driver and dependencies with the selected revision's source directory first on the classpath. The release directory stays later on the baseline classpath without colliding with baseline namespaces.

## Reproduce

Start from a fresh checkout of `v0.3.0` with the baseline commit present, JDK 25, and the Clojure CLI. Run both experiments one after another on an isolated VM with the Bash commands below. For a single launch on your current checkout, run `make compare` (engine comparison) or `make bench` (batched workload).

```bash
set -eu
clojure -P -M:compare
clojure -P -M
for launch in 1 2 3; do
  clojure -J-Xms512m -J-Xmx512m -M:compare bench/compare.clj 500 1000
done

baseline=$(mktemp -d)
git archive 162d7f426da17e8db8bff9937277f50944f5aa75 modules/grafir/src | tar -x -C "$baseline"
cp=$(clojure -Spath -M)
for root in "$baseline" "$PWD" "$PWD" "$baseline" "$baseline" "$PWD"; do
  printf 'Source directory: %s\n' "$root/modules/grafir/src"
  java -Xms512m -Xmx512m -cp "$root/modules/grafir/src:$cp" clojure.main bench/execute.clj 500 1000
done
```

For production sizing, benchmark representative traffic against your backing stores. Combine [plan review](plan-review.md) with [observed statement counts](analyze.md): a plan's cost bound counts response nodes, whereas one loader can issue multiple backend queries.
