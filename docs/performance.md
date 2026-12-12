# Measuring Grafir execution

## Development checkout compared with 0.3.0

On a Claude Code on the web VM, the batched 100-row query took **2.86 ms at
p50** on [5a6823b](https://github.com/conao3/clojure-grafir/tree/5a6823b357d9f28e6d77949a9c8ed7e5a35f28ab),
down from **3.04 ms** on [0.3.0](https://github.com/conao3/clojure-grafir/tree/004097f8c51371cfbb0b156e4802bd42575a4404).
Both the preplanned and end-to-end 100-row p50 fell in all three pairs.
The one-row end-to-end p50 rose in two pairs. In a separate per-player
resolver workload, Lacinia remained faster for 100 rows.

Each cell shows the reference followed by Grafir 5a6823b in microseconds,
using the median of three launches for each percentile. Negative changes
mean lower latency. The [36 observations](performance-5a6823b.csv) include
the launch numbers within each comparison.

| Reference | Path | Rows | p50 (µs) | p95 (µs) | p99 (µs) | p50 change |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Lacinia 1.3.0 | query | 1 | 702.1 → 625.8 | 1,103.7 → 885.7 | 3,041.8 → 1,411.5 | -10.9% |
| Lacinia 1.3.0 | query | 100 | 1,624.4 → 2,899.4 | 2,115.2 → 3,572.6 | 3,784.2 → 5,121.6 | +78.5% |
| 0.3.0 | preplanned | 1 | 291.9 → 143.4 | 468.4 → 373.5 | 628.2 → 519.0 | -50.9% |
| 0.3.0 | preplanned | 100 | 3,389.8 → 2,568.8 | 5,144.9 → 3,193.7 | 6,277.0 → 5,173.0 | -24.2% |
| 0.3.0 | end-to-end | 1 | 424.5 → 431.5 | 675.5 → 667.6 | 926.3 → 820.6 | +1.6% |
| 0.3.0 | end-to-end | 100 | 3,039.3 → 2,857.4 | 5,625.0 → 3,537.7 | 6,687.3 → 4,903.5 | -6.0% |

The engine comparison uses a rank resolver per player. The two Grafir
versions use one batch loader. Keep these experiments separate. The first
old JVM saw 4,746.5 µs for 100 rows end-to-end at p50, versus 3,039.3
and 2,993.5 µs later. In the first preplanned pair the new version's
100-row p99 increased from 6,277.0 to 7,840.0 µs. A single cloud VM
and three JVM launches leave substantial uncertainty.

The change targets the [conversion into and out of the generated shaper](architecture.md#shaper-conversion-on-the-jvm).
In a separate exploratory JFR profile of the old per-player workload
(100 rows, Clojure 1.12.4, Temurin 25, 1,000 warm-ups and 4,500 measured
calls), 70.9% of 1,307 execution samples included `kernel/shape-result`.
About 31% of all samples were in the generic conversion around the Lean
function. JFR samples guide optimization. They do not isolate the cause
of the measured differences between revisions.

To reproduce, use the [commands below](#reproduce) from 5a6823b with
`004097f8c51371cfbb0b156e4802bd42575a4404` as the baseline. Both drivers
are byte-identical across these revisions. The baseline source directory
precedes the checkout on the classpath. The two additional review and
budget namespaces are visible later on the classpath and unused by 0.3.0.
The VM resolved `grafir/core.clj` from the intended directory on both paths.

The nine JVMs ran serially on 2026-12-12 from 19:42:35 to 19:45:11 UTC.
Linux x86_64, four logical CPUs, Intel Xeon 2.10 GHz, 15 GiB RAM, no
swap, no cgroup CPU or memory cap. One-minute load went from 0.12 to
1.68. All drivers used Clojure 1.12.8, CLI 1.12.8.1686, Temurin
25.0.5.1+2 and a fixed 512 MiB heap. Dependencies were preloaded.

## Release 0.3.0 measurements

On a Claude Code on the web VM, Grafir 0.3.0 had a shorter median latency than Lacinia 1.3.0 for a one-row query and a longer one for a hundred rows. Both results held in all three launches. The [36 observations](performance-0.3.0.csv) include p50, p95 and p99 in microseconds for every case and launch.

## Grafir and Lacinia on the same query

The [comparison driver](../bench/compare.clj) compiles each schema once. Each engine receives the same GraphQL text, in-memory rows, map-backed fields and a per-parent rank resolver. The driver alternates which engine goes first in each pair. A query includes parsing, validation, planning where applicable, resolution and response shaping.

The median of the three p50 measurements was **579.0 µs for Grafir and 616.8 µs for Lacinia** with one row. With 100 rows it was **3,514.5 µs for Grafir and 1,385.4 µs for Lacinia**. This measures the cost of building an in-memory response. It excludes database calls, network traffic, JSON and HTTP.

Each speed ratio divides the reference engine's median latency at that percentile by Grafir 0.3.0's. **Higher is better** for Grafir. A ratio of 1.00 means equal latency. Each block in the p50 chart represents approximately 0.10.

| Rows | p50 speed | p95 speed | p99 speed | p50 speed vs Lacinia |
|---:|---:|---:|---:|:---|
| 1 | 1.07 | 1.23 | 2.59 | `███████████` |
| 100 | 0.39 | 0.33 | 0.46 | `████` |

## Two Grafir revisions with batched reads

The [execution driver](../bench/execute.clj) uses a single batch loader for ranks. **Preplanned** passes an existing plan to `execute` with the same context. **End-to-end** starts from GraphQL text. Both paths invoke resolvers and run the generated Lean kernel. The change in loader and fixture makes these timings a separate experiment.

The reference here is [162d7f4](https://github.com/conao3/clojure-grafir/commit/162d7f426da17e8db8bff9937277f50944f5aa75). For the end-to-end 100-row query, p50 fell from 3,061.7 to 2,508.4 µs (18.1%). The preplanned 100-row result varied across launches. In the second pair Grafir 0.3.0 took 3,301.9 µs at p50 and the reference took 3,017.7 µs.

| Path | Rows | p50 speed | p95 speed | p99 speed | p50 speed vs 162d7f4 |
|---|---:|---:|---:|---:|:---|
| Preplanned | 1 | 2.11 | 1.82 | 1.80 | `█████████████████████` |
| Preplanned | 100 | 1.23 | 1.23 | 1.16 | `████████████` |
| End-to-end | 1 | 1.39 | 1.12 | 1.13 | `██████████████` |
| End-to-end | 100 | 1.22 | 1.21 | 1.20 | `████████████` |

## Environment and method

- One Claude Code on the web Linux x86-64 VM, 2026-12-12 UTC. Four logical CPUs, Intel Xeon at 2.30 GHz, 15 GiB RAM, no swap. The 1/5/15-minute load averages were 0.16/0.04/0.01 before the runs and 1.76/0.80/0.30 afterwards.
- [Grafir v0.3.0](https://github.com/conao3/clojure-grafir/tree/004097f8c51371cfbb0b156e4802bd42575a4404), Temurin 25.0.5.1+2, Clojure CLI 1.12.8.1686, Clojure 1.12.8, fixed 512 MiB heap. Dependencies were fetched before timing. All nine JVMs ran sequentially with no concurrent builds.
- Each driver checks the complete response against the expected data before timing. A single driver thread performs 500 warm-ups and 1,000 measurements per case and engine. Each percentile is the nearest rank of elapsed time measured with `System/nanoTime`. The summaries take the median of each percentile across three JVMs before computing ratios. The CSV uses `grafir` for v0.3.0 in both experiments.
- The revision comparison uses the release driver and dependencies, with the selected revision's source directory first on the classpath. The release directory remains later on the baseline classpath. The baseline does not reference the release-only namespaces.

## Reproduce

In a fresh checkout of v0.3.0 with the baseline commit available, use JDK 25 and the Clojure CLI. Run both experiments sequentially in one isolated VM. The following Bash commands reproduce the launch order. For one launch of the current version, `make compare` runs the engine comparison and `make bench` runs the batched workload.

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

For a deployment decision, measure representative traffic and backing services. Pair [plan review](plan-review.md) with [observed statement counts](analyze.md). A plan's cost bound measures response nodes, and one loader can issue multiple queries.
