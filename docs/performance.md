# Measuring Grafir execution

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
