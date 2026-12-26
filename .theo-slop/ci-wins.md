# CI execution time

## One measured opportunity

Both ci.yml and release.yml call make check. Makefile check-clj runs the three adapter suites without integration, then test-pg calls scripts/run-pg-tests.sh and repeats 40 PostgreSQL unit tests. For full checks only, keep the separate core classpath and run the adapters once inside the ephemeral database harness. Preserve the current database-free check-fast and standalone test-pg targets.

One sequential VM comparison used prefetched dependencies, a fresh JVM per command, the same running PostgreSQL instance and Kaocha documentation output with color disabled. Timings include CLI startup. Database setup, queue time and Nix shell startup are excluded.

| Command after clojure | Tests | Assertions | Seconds |
| --- | ---: | ---: | ---: |
| -M:test --focus grafir-pg --focus grafir-sqlite --focus grafir-ddb --skip-meta :integration | 49 | 482 | 6.547790 |
| -M:test-pg | 68 | 630 | 8.387322 |
| -M:test --focus grafir-pg --focus grafir-sqlite --focus grafir-ddb | 77 | 667 | 9.478782 |

All passed. The combined namespace/test name set exactly matched the union of the first two. Elapsed time fell from 14.935112 to 9.478782 seconds, saving **5.456330 seconds per full check** here. This single sample estimates local execution savings. Verify on a hosted runner and preserve any desired PostgreSQL-only classpath check.

## Workflow coverage

CI already caches Maven, gitlibs and lean/.lake/build, cancels superseded PR runs and limits its job to 45 minutes. Release serializes dispatches and sets 45/10/30/10 minute job limits. Release has no explicit dependency cache. Neither workflow forces --max-jobs 1. No time credited for speculative cache hits or repeated nix develop calls. No workflow or actions.lock change required for the Makefile opportunity.
