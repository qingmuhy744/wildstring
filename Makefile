SHELL := /bin/bash
.DEFAULT_GOAL := help

GO ?= go
UV ?= uv
ANDROID_BUILD_TOOLS ?= 36.1.0
PYTHON ?= python3
COMPOSE ?= docker compose
PROJECT ?= wildstring-go-dev
DOCKER_BUILD_FLAGS ?=
GO_DEV_IMAGE ?= wildstring-go:dev
GO_API_PORT ?= 18791
SKIP_WEB_BUILD ?= 0
WEB_TEST_ARGS ?=
LOG_ARGS ?= -f --tail=100
SCAN_ARGS ?=
PYTEST_ARGS ?=
CACHE_ROOT := $(or $(XDG_CACHE_HOME),$(HOME)/.cache)/wildstring
export UV_CACHE_DIR ?= $(CACHE_ROOT)/uv
export PRE_COMMIT_HOME ?= $(CACHE_ROOT)/pre-commit
RUN = $(UV) run --frozen --project scripts
ANDROID_JAVA_HOME ?= $(shell \
	if [ -n "$${JAVA_HOME:-}" ] && [ -x "$${JAVA_HOME}/bin/java" ] && "$${JAVA_HOME}/bin/java" -version 2>&1 | grep -q 'version "21\.'; then \
		printf '%s' "$${JAVA_HOME}"; \
	elif [ -x /opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home/bin/java ]; then \
		printf '%s' /opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home; \
	elif [ -x /usr/local/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home/bin/java ]; then \
		printf '%s' /usr/local/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home; \
	else \
		candidate=$$(/usr/libexec/java_home -v 21 2>/dev/null || true); \
		if [ -n "$$candidate" ] && [ -x "$$candidate/bin/java" ] && "$$candidate/bin/java" -version 2>&1 | grep -q 'version "21\.'; then \
			printf '%s' "$$candidate"; \
		elif command -v java >/dev/null 2>&1 && java -version 2>&1 | grep -q 'version "21\.'; then \
			java -XshowSettings:properties -version 2>&1 | sed -n 's/^[[:space:]]*java\.home = //p' | head -n 1; \
		fi; \
	fi)
ANDROID_SDK_DIR ?= $(shell \
	for candidate in "$${ANDROID_HOME:-}" "$${ANDROID_SDK_ROOT:-}" "$$HOME/Android/Sdk" "$$HOME/Library/Android/sdk" "/usr/local/lib/android/sdk"; do \
		if [ -n "$$candidate" ] && [ -d "$$candidate/platform-tools" ]; then printf '%s' "$$candidate"; break; fi; \
	done)
ANDROID = test -x "$(ANDROID_JAVA_HOME)/bin/java" && "$(ANDROID_JAVA_HOME)/bin/java" -version 2>&1 | grep -q 'version "21\.' || { echo "Android Gradle requires JDK 21; install JDK 21 or set ANDROID_JAVA_HOME" >&2; exit 1; }; $(if $(ANDROID_SDK_DIR),ANDROID_HOME="$(ANDROID_SDK_DIR)" ANDROID_SDK_ROOT="$(ANDROID_SDK_DIR)",) JAVA_HOME="$(ANDROID_JAVA_HOME)" PATH="$(ANDROID_JAVA_HOME)/bin:$$PATH" ./frontend/android/gradlew -p frontend/android --console=plain
ANDROID_TEST_ARGS ?=
ANDROID_TEST_CLASSES ?=
ANDROID_TEST_REPEAT ?= 1
ANDROID_TEST_RETRIES ?= 1
ANDROID_TEST_BACKEND ?=
ANDROID_TEST_DISABLE_ANIMATIONS ?= 0
DEV_WEB_HOST ?= 127.0.0.1
DOCKER = $(COMPOSE) --project-directory "$(CURDIR)" --env-file .env -p "$(PROJECT)" -f deploy/compose.go.yaml

.PHONY: help env setup sync dev dev-web android-design import-music check hooks-check lint format format-check security test test-tools build-web icons browser-install test-web test-large-web test-browse-web test-transcoding-web web-test-server shots ci health docker-config docker-build docker-delta docker-up docker-pull docker-down docker-status docker-logs docker-smoke docker-import docker-test fingerprint-check
##@ WildString
help: ## Show commands grouped by area
	@awk 'BEGIN {FS = ":.*## "} /^##@ / {printf "\n%s\n",substr($$0,5)} /^[a-zA-Z0-9_-]+:.*## / {printf "  make %-29s %s\n", $$1, $$2}' $(MAKEFILE_LIST)

##@ Performance
BENCH_SIZE ?= small
BENCH_TARGETS ?= go-pg=wildstring-go:dev
export BENCH_SIZE BENCH_TARGETS BENCH_OUT BENCH_COMPARE BENCH_CACHE BENCH_TRACKS BENCH_SECONDS BENCH_RATE
export K6_BIN K6_IMAGE BENCH_POSTGRES_IMAGE

.PHONY: bench bench-compare bench-web
bench-web: build-web ## Measure Web playback and large lists with an isolated Chromium fixture
	cd frontend/web && WILDSTRING_TEST_PODCAST=1 WILDSTRING_TEST_BOOKSHELF=1 npm exec -- playwright test --config=playwright.bench.ts --project=desktop
bench: ## Run the isolated k6 benchmark manually
	$(RUN) python benchmarks/run.py

bench-compare: ## Render BENCH_COMPARE JSON reports as Markdown
	$(PYTHON) benchmarks/compare.py

##@ Development
env: ## Create local .env and directories without overwriting settings
	$(PYTHON) scripts/setup.py

sync: ## Install locked Python and Web dependencies
	$(UV) sync --locked --project scripts
	$(GO) -C backend-go mod download
	npm --prefix frontend/web ci

setup: env sync ## Set up dependencies and install the local Git hook
	$(RUN) pre-commit install --install-hooks

dev: build-web ## Start Go against the configured development PostgreSQL database
	$(GO) -C backend-go run .

dev-web: ## Run React at 127.0.0.1:18781 with an API proxy
	npm --prefix frontend/web run dev -- --host "$(DEV_WEB_HOST)"

android-design: ## Preview the Android design at http://127.0.0.1:18782/android-v1.html
	$(RUN) python -m http.server 18782 --bind 127.0.0.1 --directory docs/design

##@ Android
.PHONY: android-check android-test android-assemble android-codeql android-package android-ci android-connected-test android-instrumented-test android-test-api android-locks android-release android-release-smoke
android-check: ## Run Android Lint (requires JDK 21 and Android SDK 37)
	$(ANDROID) :app:lintDebug

android-test: ## Run Android unit tests and compile instrumented tests
	$(ANDROID) :app:testDebugUnitTest :app:verifyRoborazziDebug :app:compileDebugAndroidTestKotlin

.PHONY: android-screenshots android-screenshots-record
android-screenshots: ## Compare native Phone and Pad screenshots in the JVM
	$(ANDROID) :app:verifyRoborazziDebug

android-screenshots-record: ## Replace native reference screenshots after an intentional design change
	$(ANDROID) :app:verifyRoborazziDebug -Proborazzi.test.record=true

android-assemble: ## Build an installable debug APK
	$(ANDROID) :app:assembleDebug

android-codeql: ## Compile Kotlin without incremental or build caches for CodeQL extraction
	$(ANDROID) --no-daemon --no-build-cache --rerun-tasks -Pwildstring.skipNativeBuild=true -Pkotlin.incremental=false -Pkotlin.compiler.execution.strategy=in-process :app:assembleDebug

android-package: android-assemble ## Copy APK and SHA256SUMS into artifacts/android
	$(PYTHON) scripts/package_android.py

ANDROID_PR_TASKS := :app:assembleDebug :app:testDebugUnitTest :app:verifyRoborazziDebug :app:compileDebugAndroidTestKotlin :app:lintDebug
.PHONY: android-pr-ci
android-pr-ci: ## Verify and package debug builds for ordinary Android PRs
	$(ANDROID) $(ANDROID_PR_TASKS)
	$(PYTHON) scripts/package_android.py

android-ci: ## Run Android PR checks plus R8 and release lint
	$(ANDROID) $(ANDROID_PR_TASKS) :app:assembleRelease :app:lintRelease
	$(PYTHON) scripts/package_android.py

android-release: ## Build and verify signed universal and per-ABI release APKs (requires ANDROID signing environment)
	@test -n "$$ANDROID_KEYSTORE_PATH" -a -n "$$ANDROID_KEYSTORE_PASSWORD" -a -n "$$ANDROID_KEY_ALIAS" -a -n "$$ANDROID_KEY_PASSWORD" || (echo "Missing Android release signing configuration" >&2; exit 1)
	$(ANDROID) -Pwildstring.abiSplits=true :app:assembleRelease :app:lintRelease
	@for apk in frontend/android/app/build/outputs/apk/release/*.apk; do \
		"$(ANDROID_SDK_DIR)/build-tools/$(ANDROID_BUILD_TOOLS)/apksigner" verify --verbose --print-certs "$$apk"; \
	done
	$(PYTHON) scripts/package_android.py --variant release

android-release-smoke: ## Install and smoke-test the signed release APK on a disposable device
	$(PYTHON) scripts/smoke_android_release.py

android-test-api: ## Start a disposable synthetic API for local Android regression
	WILDSTRING_WEB_TEST_PORT=19885 WILDSTRING_TEST_LARGE_LIBRARY=1 WILDSTRING_TEST_API_ONLY=1 $(RUN) python scripts/serve_web_tests.py

android-connected-test: ## Run native UI/playback tests on a connected emulator/device
	rm -rf frontend/android/app/build/outputs/androidTest-results/connected/debug
	$(ANDROID) :app:connectedDebugAndroidTest $(ANDROID_TEST_ARGS)
	$(PYTHON) scripts/check_android_test_results.py

android-instrumented-test: ## Run native UI tests one class per process with class-level retries (device required)
	$(ANDROID) :app:assembleDebug :app:assembleDebugAndroidTest
	$(if $(ANDROID_SDK_DIR),PATH="$(ANDROID_SDK_DIR)/platform-tools:$$PATH",) $(PYTHON) scripts/run_android_instrumented.py --classes "$(ANDROID_TEST_CLASSES)" --repeat $(ANDROID_TEST_REPEAT) --retries $(ANDROID_TEST_RETRIES) $(if $(ANDROID_TEST_BACKEND),--arg realBackend=$(ANDROID_TEST_BACKEND)) $(if $(filter 1 true,$(ANDROID_TEST_DISABLE_ANIMATIONS)),--disable-animations)

ANDROID_EMU_AVD ?= wildstring-phone
ANDROID_EMU_PORT ?= 5566
ANDROID_EMU_WINDOW ?= 0
ANDROID_EMU_GPU ?= auto
ANDROID_EMU_CI_GPU ?= swangle
ANDROID_EMU_CORES ?= 4
ANDROID_EMU_TIMEOUT ?= 180
ANDROID_EMU_KEEP ?= 0

.PHONY: android-emu android-emu-pad android-emu-ci android-emu-stop
android-emu: ## Start/reuse Phone emulator (headless, auto GPU, 4 cores) and install debug APK
	@$(PYTHON) scripts/android_emu.py \
		--sdk-dir "$(ANDROID_SDK_DIR)" \
		--avd "$(ANDROID_EMU_AVD)" \
		--port "$(ANDROID_EMU_PORT)" \
		--gpu "$(ANDROID_EMU_GPU)" \
		--window "$(ANDROID_EMU_WINDOW)" \
		--cores "$(ANDROID_EMU_CORES)" \
		--timeout "$(ANDROID_EMU_TIMEOUT)"
	$(ANDROID) :app:assembleDebug
	@"$(ANDROID_SDK_DIR)/platform-tools/adb" -s "emulator-$(ANDROID_EMU_PORT)" install -r -t -g frontend/android/app/build/outputs/apk/debug/app-debug.apk
	@"$(ANDROID_SDK_DIR)/platform-tools/adb" -s "emulator-$(ANDROID_EMU_PORT)" shell am start -n com.wildstring.app.dev/com.wildstring.app.MainActivity
	@echo "Ready: emulator-$(ANDROID_EMU_PORT) ($(ANDROID_EMU_AVD)) -> com.wildstring.app.dev"

android-emu-pad: ## Start/reuse Pad emulator (2560x1600) and install debug APK
	$(MAKE) android-emu ANDROID_EMU_AVD=wildstring-pad ANDROID_EMU_PORT=5568

android-emu-ci: ## Run Android UI tests locally with CI parity (Phone AVD, swangle, no animations, synthetic API)
	$(ANDROID) :app:assembleDebug :app:assembleDebugAndroidTest
	@set -euo pipefail; \
	sdk_dir="$(ANDROID_SDK_DIR)"; \
	adb_bin="$$sdk_dir/platform-tools/adb"; \
	test -x "$$adb_bin" || adb_bin="$$(command -v adb || true)"; \
	test -n "$$adb_bin" || { echo "adb not found; install Android SDK platform-tools or set ANDROID_HOME" >&2; exit 1; }; \
	export PATH="$$(dirname "$$adb_bin"):$$PATH"; \
	serial="emulator-$(ANDROID_EMU_PORT)"; \
	started_emu=0; \
	started_api=0; \
	cleanup() { \
		if [ "$$started_api" = "1" ]; then bash scripts/ci_synthetic_api.sh stop || true; fi; \
		if [ "$$started_emu" = "1" ] && [ "$(ANDROID_EMU_KEEP)" != "1" ]; then \
			"$$adb_bin" -s "$$serial" emu kill >/dev/null 2>&1 || true; \
			for _ in 1 2 3 4 5; do \
				"$$adb_bin" devices | awk 'NR > 1 { print $$1 }' | grep -qx "$$serial" || break; \
				sleep 1; \
			done; \
		fi; \
	}; \
	trap cleanup EXIT; \
	if ! "$$adb_bin" devices | awk 'NR > 1 && $$2 == "device" { print $$1 }' | grep -qx "$$serial"; then \
		started_emu=1; \
	fi; \
	$(PYTHON) scripts/android_emu.py \
		--sdk-dir "$$sdk_dir" \
		--avd "$(ANDROID_EMU_AVD)" \
		--port "$(ANDROID_EMU_PORT)" \
		--gpu "$(ANDROID_EMU_CI_GPU)" \
		--window "$(ANDROID_EMU_WINDOW)" \
		--cores "$(ANDROID_EMU_CORES)" \
		--timeout "$(ANDROID_EMU_TIMEOUT)"; \
	backend_url="$(ANDROID_TEST_BACKEND)"; \
	before_retry="$${ANDROID_TEST_BEFORE_RETRY:-}"; \
	if [ -z "$$backend_url" ]; then \
		started_api=1; \
		bash scripts/ci_synthetic_api.sh start artifacts/android-synthetic-api.log; \
		backend_url="http://10.0.2.2:19882/"; \
		before_retry="bash scripts/ci_synthetic_api.sh restart artifacts/android-synthetic-api-retry.log"; \
	fi; \
	ANDROID_SERIAL="$$serial" ANDROID_TEST_BEFORE_RETRY="$$before_retry" \
		$(PYTHON) scripts/run_android_instrumented.py \
		--disable-animations \
		--arg "realBackend=$$backend_url" \
		--classes "$(ANDROID_TEST_CLASSES)" \
		--repeat "$(ANDROID_TEST_REPEAT)" \
		--retries "$(ANDROID_TEST_RETRIES)"

android-emu-stop: ## Stop running local Android emulators
	@adb_bin="$(ANDROID_SDK_DIR)/platform-tools/adb"; \
	test -x "$$adb_bin" || adb_bin="$$(command -v adb || true)"; \
	test -n "$$adb_bin" || { echo "adb not found" >&2; exit 1; }; \
	for s in $$("$$adb_bin" devices | awk 'NR > 1 && $$1 ~ /^emulator-/ { print $$1 }'); do \
		echo "Stopping $$s..."; \
		"$$adb_bin" -s "$$s" emu kill >/dev/null 2>&1 || true; \
	done

android-locks: ## Refresh Android dependency locks and SHA-256 verification metadata
	$(ANDROID) :app:assembleDebug :app:testDebugUnitTest :app:lintDebug :app:assembleDebugAndroidTest --write-locks --write-verification-metadata sha256
	$(ANDROID) :app:assembleRelease :app:lintRelease --write-locks --write-verification-metadata sha256

##@ Maintenance
.PHONY: clean clean-artifacts
clean-artifacts: ## Remove reproducible browser reports and local CI outputs, keeping packages
	rm -rf artifacts/{browser-tests,ui-build,ui-verification,screens-verification} frontend/web/{test-results,playwright-report} frontend/android/app/build/{reports,outputs/roborazzi}

clean: ## Clean build artifacts
	rm -rf artifacts/*.noindex dist/ build/

import-music: ## Import an absolute SOURCE into LIBRARY with the configured PostgreSQL connection
	@test -n "$(LIBRARY)" && test -n "$(SOURCE)"
	$(GO) -C backend-go run . import-music "$(LIBRARY)" "$(SOURCE)"

.PHONY: upload-music
upload-music: ## Upload a music folder or file with ws (TARGET and LIBRARY required)
	@test -n "$(TARGET)" && test -n "$(LIBRARY)" || (echo "Usage: make upload-music TARGET=/path/to/music LIBRARY=id [SERVER=https://example.org]" >&2; exit 1)
	$(GO) -C backend-go run . ws upload music "$$(realpath -- "$$TARGET")" --library "$(LIBRARY)" $${SERVER:+--server "$$SERVER"}

##@ Checks and visual regression
hooks-check: ## Check tracked and new project files
	$(RUN) python scripts/run_pre_commit.py

.PHONY: ui-tokens test-ui audit-ui ui-tokens-tighten check-fast
check-fast: go-check ui-tokens ## Check changed files since main plus Go and UI budgets
	$(RUN) python scripts/run_pre_commit.py --since-main

ui-tokens-tighten: ## Remove resolved exceptions from the UI budgets
	$(RUN) python scripts/check_ui_tokens.py --tighten

ui-tokens: ## Check Web and Android UI token budgets
	$(RUN) python scripts/check_ui_tokens.py
	$(RUN) pytest -q -c scripts/pyproject.toml scripts/tests/test_check_ui_tokens.py

test-ui: ## Check the test-only UI kit without changing the production build
	cd frontend/web && npm exec -- vite build --mode test --outDir ../../artifacts/ui-build --emptyOutDir && npm exec -- playwright test --config=playwright.ui.ts

audit-ui: build-web ## Check representative desktop screens on a synthetic library
	cd frontend/web && WILDSTRING_TEST_PODCAST=1 npm exec -- playwright test --config=playwright.audit.ts --project=desktop

check: go-check hooks-check ui-tokens ## Run pre-commit, including Ruff, security and Web checks

CODEQL_LANGS ?=

.PHONY: codeql-local
codeql-local: ## Run CodeQL locally with the CI query configuration
	python3 scripts/run_codeql_local.py $(if $(CODEQL_LANGS),--languages "$(CODEQL_LANGS)")

lint: ## Lint Python without modifying files
	$(RUN) ruff check --config scripts/pyproject.toml scripts

format: ## Format Python and Web sources
	$(RUN) ruff format --config scripts/pyproject.toml scripts
	npm --prefix frontend/web run format

format-check: ## Check formatting without modifying files
	$(RUN) ruff format --config scripts/pyproject.toml --check scripts
	npm --prefix frontend/web run format:check

security: ## Scan development and maintenance scripts
	$(RUN) bandit -r scripts -ll -c scripts/pyproject.toml

##@ Tests and Web builds
test: go-test test-tools ## Run server and development-tool tests

test-tools: ## Run the development and release tool tests
	$(RUN) pytest -c scripts/pyproject.toml scripts/tests $(PYTEST_ARGS)

build-web: ## Build the versioned Web release input
	if [ "$(SKIP_WEB_BUILD)" != "1" ]; then npm --prefix frontend/web run build; fi

icons: ## Regenerate the transparent favicon from its SVG source (requires Chromium)
	npm --prefix frontend/web run icons

browser-install: ## Install Chromium for the Web integration tests
	npm --prefix frontend/web exec -- playwright install chromium

.PHONY: test-affected test-affected-desktop
test-affected: ## Detect stale test assertions and run backend/Web tests affected by current git changes
	$(RUN) python scripts/test_affected.py --fail-on-stale --run

test-affected-desktop: ## Fast local run of affected backend tests and desktop Playwright specs
	$(RUN) python scripts/test_affected.py --fail-on-stale --run --desktop-only

test-web: build-web ## Run default desktop and mobile smoke specs (special fixtures have separate targets)
	$(PYTHON) scripts/web_suites.py $@ $(WEB_TEST_ARGS)

.PHONY: test-podcast-web test-gdrive-web
test-gdrive-web: build-web ## Verify Google Drive storage with the isolated fixture
	$(PYTHON) scripts/web_suites.py $@ $(WEB_TEST_ARGS)

.PHONY: test-publisher-web
test-publisher-web: build-web ## Verify publisher confirmation, correction and browsing on desktop
	$(PYTHON) scripts/web_suites.py $@ $(WEB_TEST_ARGS)

.PHONY: test-libraries-web
test-libraries-web: build-web ## Verify library selection, owner configuration, grants and personal podcast follows
	$(PYTHON) scripts/web_suites.py $@ $(WEB_TEST_ARGS)

test-podcast-web: build-web ## Verify radio playback, episode downloads, directory search, OPML and identity management
	$(PYTHON) scripts/web_suites.py $@ $(WEB_TEST_ARGS)

test-large-web: build-web ## Verify real API pagination and continuous playback with 257 album tracks
	$(PYTHON) scripts/web_suites.py $@ $(WEB_TEST_ARGS)

test-browse-web: build-web ## Verify continuous browsing, pinyin jumps and compact album rows against a real API
	$(PYTHON) scripts/web_suites.py $@ $(WEB_TEST_ARGS)

test-catalog-web: build-web ## Verify sorting, remembered preferences and continuous multi-disc playback
	$(PYTHON) scripts/web_suites.py $@ $(WEB_TEST_ARGS)

test-transcoding-web: build-web ## Verify real AAC playback and seeking (requires FFmpeg)
	@if command -v ffmpeg >/dev/null && command -v ffprobe >/dev/null; then $(PYTHON) scripts/web_suites.py $@ $(WEB_TEST_ARGS); else echo "AAC browser tests skipped: install FFmpeg or run on CI."; fi

web-test-server: ## Internal: serve a disposable library for browser tests
	$(RUN) python scripts/serve_web_tests.py

##@ Local fixtures
CONFIG ?= .env.test.toml
SERVER ?=
HOST ?=
PORT ?=
LOCAL_ENV_ARGS ?=

.PHONY: local-env-init local-env-apply local-env-up local-env-verify local-env-reset
local-env-init: ## Create private .env.test.toml (0600) from .env.test.example.toml
	@$(PYTHON) scripts/local_env.py init --config "$(CONFIG)" $(if $(filter 1,$(FORCE)),--force) $(LOCAL_ENV_ARGS)

local-env-apply: ## Apply TOML real media/credentials config to a running server (idempotent)
	@$(RUN) python scripts/local_env.py apply --config "$(CONFIG)" $(if $(SERVER),--server "$(SERVER)") $(if $(filter 1,$(ALLOW_REMOTE)),--allow-remote) $(if $(filter 1,$(VERIFY)),--verify) $(if $(filter 1,$(LIVE)),--live) $(LOCAL_ENV_ARGS)

local-env-up: ## Start an isolated local test server and sync/import configured real media & keys
	@$(RUN) python scripts/local_env.py up --config "$(CONFIG)" $(if $(HOST),--host "$(HOST)") $(if $(PORT),--port "$(PORT)") $(if $(filter 1,$(ONCE)),--once) $(if $(filter 1,$(NO_SYNC)),--no-sync) $(if $(filter 1,$(VERIFY)),--verify) $(if $(filter 1,$(LIVE)),--live) $(LOCAL_ENV_ARGS)

local-env-verify: ## Verify a running server matches TOML config (use LIVE=1 for external probes)
	@$(RUN) python scripts/local_env.py verify --config "$(CONFIG)" $(if $(SERVER),--server "$(SERVER)") $(if $(filter 1,$(ALLOW_REMOTE)),--allow-remote) $(if $(filter 1,$(LIVE)),--live) $(LOCAL_ENV_ARGS)

local-env-reset: ## Reset isolated test data_dir (keeps sources intact) and re-import
	@$(RUN) python scripts/local_env.py reset --config "$(CONFIG)" $(if $(HOST),--host "$(HOST)") $(if $(PORT),--port "$(PORT)") $(if $(filter 1,$(YES)),--yes) $(if $(filter 1,$(SERVE)),--serve) $(if $(filter 1,$(NO_SYNC)),--no-sync) $(if $(filter 1,$(VERIFY)),--verify) $(if $(filter 1,$(LIVE)),--live) $(LOCAL_ENV_ARGS)

##@ Verification
shots: ## Capture screenshots through scripts/agent_shot.sh
	bash scripts/agent_shot.sh $(ARGS)

.PHONY: dependency-audit
dependency-audit: ## Audit complete Web and provider npm lockfiles, including build dependencies
	$(PYTHON) scripts/audit_web_dependencies.py

ci: check dependency-audit test test-ui audit-ui test-web test-podcast-web test-publisher-web test-libraries-web test-large-web test-browse-web test-catalog-web test-transcoding-web test-gdrive-web ## Run checks, backend tests, Web build and browser tests (install Chromium first)
	$(UV) lock --check --project scripts

health: ## Check the local Go API
	curl -fsS http://127.0.0.1:$(GO_API_PORT)/health/ready

##@ Containers
.PHONY: trial-deploy trial-android-env
trial-deploy: ## Back up and update a trial API and signed Dev APK (TRIAL_ARGS=--dry-run)
	@$(RUN) python scripts/trial_deploy.py $(TRIAL_ARGS)

trial-android-env:
	@printf '%s\n' "$(ANDROID_JAVA_HOME)" "$(ANDROID_SDK_DIR)" "$(ANDROID_BUILD_TOOLS)"

docker-config: env ## Validate resolved Compose configuration
	$(DOCKER) config --quiet

docker-build: env ## Build backend image with the React Web UI
	docker build $(DOCKER_BUILD_FLAGS) -f deploy/Dockerfile.go -t "$${WILDSTRING_GO_IMAGE:-$(GO_DEV_IMAGE)}" --build-arg WILDSTRING_APP_VERSION --build-arg WILDSTRING_COMMIT_SHA .

docker-delta: ## Compare compressed layers (IMAGE=repository PREVIOUS=tag CURRENT=tag-or-digest)
	@$(PYTHON) scripts/docker_delta.py "$(IMAGE)" "$(PREVIOUS)" "$(CURRENT)"

docker-up: docker-build ## Build and start the local Go API and PostgreSQL
	$(MAKE) docker-start

.PHONY: docker-start
docker-start: env ## Start the prebuilt local image with PostgreSQL
	WILDSTRING_GO_IMAGE="$${WILDSTRING_GO_IMAGE:-$(GO_DEV_IMAGE)}" $(DOCKER) up -d --no-build --wait --wait-timeout 90

docker-test: env ## Run the Go integration tests with isolated PostgreSQL and FFmpeg
	docker build $(DOCKER_BUILD_FLAGS) -f deploy/Dockerfile.tests -t wildstring-go-tests:dev .
	$(DOCKER) -f deploy/compose.tests.yaml run --rm tests

docker-pull: env ## Pull and run WILDSTRING_GO_IMAGE configured in .env
	$(DOCKER) pull
	$(DOCKER) up -d --no-build --wait --wait-timeout 60

docker-down: env ## Stop the project; preserve its data volume
	$(DOCKER) -f deploy/compose.tests.yaml down

docker-status: env ## Show project container status
	$(DOCKER) ps

docker-logs: env ## Follow application logs
	$(DOCKER) logs $(LOG_ARGS)

docker-smoke: env ## Verify packaged Web, readiness, FFmpeg, Poppler and unprivileged execution
	$(DOCKER) exec -T api sh -ec 'test "$$(id -u)" != 0; test -s /app/web/index.html; test -w /data; command -v ffmpeg fpcalc pdftotext; wildstring-go healthcheck'
	$(MAKE) health

docker-import: env ## Import a mounted SOURCE into LIBRARY
	@test -n "$(LIBRARY)" && test -n "$(SOURCE)"
	$(DOCKER) exec -T api wildstring-go import-music "$(LIBRARY)" "$(SOURCE)"

fingerprint-check: ## Check the optional native Chromaprint fingerprint tool
	fpcalc -version

##@ MCP
.PHONY: mcp
mcp: ## Connect an MCP stdio client to the configured server
	@$(GO) -C backend-go run . mcp-stdio

.PHONY: mcp-remote-smoke
mcp-remote-smoke: ## Check a deployed Streamable HTTP MCP endpoint with a scoped token
	$(RUN) python scripts/mcp_remote_smoke.py

.PHONY: test-mcp-setup
test-mcp-setup: ## Check external-client MCP templates without credentials or external services
	node --experimental-strip-types --test frontend/web/tests/mcp-setup.node.mjs

##@ Go
.PHONY: go-check go-test go-test-pg
go-check: ## Verify Go formatting and static analysis
	@goroot="$$($(GO) env GOROOT)"; unformatted="$$($$goroot/bin/gofmt -l backend-go)"; \
		if [ -n "$$unformatted" ]; then printf '%s\n' "$$unformatted"; exit 1; fi
	$(GO) -C backend-go vet ./...

go-test: ## Run Go tests, including PostgreSQL when a test DSN is set
	@if [ -z "$$WILDSTRING_TEST_POSTGRES_DSN" ]; then echo "WILDSTRING_TEST_POSTGRES_DSN not set: skipping PostgreSQL integration tests. Run make go-test-pg for isolated PostgreSQL."; fi
	$(GO) -C backend-go test $(GO_TEST_FLAGS) ./...

go-test-pg: ## Run all Go tests with an isolated PostgreSQL container
	$(RUN) python scripts/go_test_pg.py $(GO) -C backend-go test $(GO_TEST_FLAGS) ./...
