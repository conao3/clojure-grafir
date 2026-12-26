GENERATED := modules/grafir/src/grafir/generated
LINT_PATHS := build.clj modules/grafir/src modules/grafir/test modules/grafir-pg/src modules/grafir-pg/test modules/grafir-sqlite modules/grafir-ddb playground/server.clj test-oracle/runner.clj examples/plan_report.clj examples/contracts/src bench scripts/check-examples.clj scripts/check-otel.clj

.PHONY: check check-fast check-generated check-lint check-clj audit generate format test-core test-pg test-oracle jar deploy

PG_UNIT_FOCUS := --focus grafir-pg
check: PG_UNIT_FOCUS :=

check-fast:
	nix fmt -- --ci
	lake -d lean build --wfail
	leankeel --output text source check-source --config lean/leankeel.toml --paths lean
	$(MAKE) check-generated
	$(MAKE) check-lint
	$(MAKE) check-clj PG_UNIT_FOCUS="$(PG_UNIT_FOCUS)"

check: check-fast test-oracle test-pg check-examples test-otel

.PHONY: check-examples bench compare test-otel playground
compare:
	clojure -J-Xms512m -J-Xmx512m -M:compare bench/compare.clj 500 1000

test-otel:
	clojure -M:otel scripts/check-otel.clj

playground:
	clojure -M playground/server.clj

.PHONY: check-contracts check-cljsound
check-contracts:
	cd examples/contracts && clojure -M -m leaderboard.board

check-cljsound:
	bash scripts/check-cljsound.sh

check-examples:
	clojure -M scripts/check-examples.clj README.md docs/plan-review.md docs/analyze.md docs/generics.md docs/operation-review.md docs/http.md docs/postgres.md

bench:
	clojure -J-Xms512m -J-Xmx512m -M bench/execute.clj 500 1000

generate:
	lake -d lean build --wfail
	leanfran generate

check-generated:
	bash scripts/check-generated.sh

check-lint:
	clj-kondo --lint $(LINT_PATHS)
	cljstyle check $(LINT_PATHS)

check-clj:
	clojure -M:test-core
	clojure -M:test $(PG_UNIT_FOCUS) --focus grafir-sqlite --focus grafir-ddb --skip-meta :integration

test-core:
	clojure -M:test-core

test-pg:
	bash scripts/run-pg-tests.sh

test-oracle:
	test -d test-oracle/node_modules || (cd test-oracle && npm ci)
	node test-oracle/run.mjs

audit:
	lake -d audit build --wfail

format:
	nix fmt
	cljstyle fix $(LINT_PATHS)

jar:
	clojure -T:build jar

deploy:
	clojure -T:build deploy
