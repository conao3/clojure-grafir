# CI execution time

## One measured saving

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

## Workflow checks

ci.yml caches Maven, Git libraries and Lean build output. Both workflows have concurrency groups and every job has a timeout. Neither sets --max-jobs 1. Release lacks a matching dependency cache. No measured saving is assigned to cache changes, repeated Nix shell entry or publishing from the tagged checkout. No action reference or actions.lock update is needed for the measured change.
