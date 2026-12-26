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

## Alternative for the same duplication from commit 0c99c4e

The estimates overlap. Do not add them. This option retains PostgreSQL classpath isolation.

Both CI and release verification run make check. Makefile lines 14 and 50-58 first run PostgreSQL unit tests alongside SQLite and DynamoDB, then scripts/run-pg-tests.sh runs the whole PostgreSQL suite via :test-pg. The second pass includes those same 40 tests and 445 assertions.

For full checks only, omit the first PostgreSQL focus and retain the later suite. Keep the current standalone check-fast and check-clj coverage. This defers PostgreSQL unit failures until the database pass.

Measured on the baseline VM with prefetched dependencies and fresh JVMs. A runs Makefile line 52 with --no-color. B removes only --focus grafir-pg. All invocations passed. A ran 49 tests and B ran 9.

| Order | A seconds | B seconds | Saved seconds |
| --- | ---: | ---: | ---: |
| AB | 5.810 | 4.917 | 0.893 |
| BA | 6.390 | 4.987 | 1.403 |
| AB | 6.385 | 4.490 | 1.895 |
| BA | 6.307 | 5.054 | 1.253 |

Median paired saving is 1.328 execution seconds per full check. This is a local estimate of the affected step, excluding queue time. Hosted runner and JDK differences may change it.
