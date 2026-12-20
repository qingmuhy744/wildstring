SHELL := /bin/bash
.DEFAULT_GOAL := help

UV ?= uv
PYTHON ?= python3
COMPOSE ?= docker compose
PROJECT ?= wildstring
TEST_RUNTIME_IMAGE ?= wildstring:dev
TEST_BUILDER_IMAGE ?= wildstring-builder:dev
TEST_IMAGE ?= wildstring-tests:dev
SKIP_RUNTIME_BUILD ?= 0
SKIP_WEB_BUILD ?= 0
WEB_TEST_ARGS ?=
LOG_ARGS ?= -f --tail=100
SCAN_ARGS ?=
PYTEST_ARGS ?=
export UV_CACHE_DIR ?= $(CURDIR)/.cache/uv
export PRE_COMMIT_HOME ?= $(CURDIR)/.cache/pre-commit
RUN = $(UV) run --frozen --project backend --extra community-sources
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
DOCKER = $(COMPOSE) --project-directory "$(CURDIR)" --env-file .env -p "$(PROJECT)" -f deploy/compose.yaml

.PHONY: help env setup sync dev dev-web android-design scan import-music admin check hooks-check lint format format-check security test build-web icons browser-install test-web test-large-web test-browse-web test-transcoding-web web-test-server shots ci health docker-config docker-build docker-delta docker-up docker-pull docker-down docker-status docker-logs docker-smoke docker-scan docker-import docker-admin docker-test fingerprint-check

help: ## Show available commands
	@awk 'BEGIN {FS = ":.*## "} /^[a-zA-Z_-]+:.*## / {printf "  make %-17s %s\n", $$1, $$2}' $(MAKEFILE_LIST)

BENCH_SIZE ?= small
BENCH_TARGETS ?= python-1w=wildstring:dev
export BENCH_SIZE BENCH_TARGETS BENCH_OUT BENCH_COMPARE BENCH_CACHE BENCH_TRACKS BENCH_SECONDS BENCH_RATE
export K6_BIN K6_IMAGE BENCH_POSTGRES_IMAGE

.PHONY: bench bench-compare bench-web
bench-web: build-web ## Measure Web playback and large lists with an isolated Chromium fixture
	cd frontend/web && WILDSTRING_TEST_PODCAST=1 WILDSTRING_TEST_BOOKSHELF=1 npm exec -- playwright test --config=playwright.bench.ts --project=desktop
bench: ## Run the isolated k6 benchmark manually
	$(RUN) python benchmarks/run.py

bench-compare: ## Render BENCH_COMPARE JSON reports as Markdown
	$(PYTHON) benchmarks/compare.py

env: ## Create local .env and directories without overwriting settings
	$(PYTHON) scripts/setup.py

sync: ## Install locked Python and Web dependencies
	$(UV) sync --locked --project backend --extra community-sources
	npm --prefix frontend/web ci

.PHONY: source-plugins source-providers-check test-native-plugin
source-providers-check: ## Verify provider subsets against integrity-pinned upstream archives
	$(RUN) python scripts/vendor_source_providers.py --check

source-plugins: ## Package independently importable community source ZIPs
	npm --prefix plugins/node-runtime ci --ignore-scripts
	npm --prefix plugins/node-runtime test
	node scripts/build_source_runtimes.mjs
	$(RUN) python scripts/package_source_plugins.py

test-native-plugin: ## Compile a synthetic Nuitka module and test ZIP installation, invocation and upgrade
	$(UV) run --no-project --python 3.12 --with Nuitka==2.8.10 python -m nuitka --module --output-dir=.cache/plugin-native --remove-output --no-pyi-file tests/fixtures/plugins/native_core.py
	WILDSTRING_NATIVE_PLUGIN_DIR="$(CURDIR)/.cache/plugin-native" $(RUN) pytest -c backend/pyproject.toml backend/tests/test_source_plugins.py -k native_module -q

setup: env sync ## Set up dependencies and install the local Git hook
	$(RUN) pre-commit install --install-hooks

dev: env ## Run the Python API at 127.0.0.1:18780 with reload
	$(RUN) python -m wildstring

dev-web: ## Run React at 127.0.0.1:18781 with an API proxy
	npm --prefix frontend/web run dev -- --host "$(DEV_WEB_HOST)"

android-design: ## Preview the Android design at http://127.0.0.1:18782/android-v1.html
	$(RUN) python -m http.server 18782 --bind 127.0.0.1 --directory docs/design

.PHONY: android-check android-test android-assemble android-codeql android-package android-ci android-connected-test android-instrumented-test android-test-api android-locks android-release android-release-smoke
android-check: ## Run Android Lint (requires JDK 21 and Android SDK 37)
	$(ANDROID) :app:lintDebug

android-test: ## Run Android unit tests and compile instrumented tests
	$(ANDROID) :app:testDebugUnitTest :app:compileDebugAndroidTestKotlin

android-assemble: ## Build an installable debug APK
	$(ANDROID) :app:assembleDebug

android-codeql: ## Compile Kotlin without incremental or build caches for CodeQL extraction
	$(ANDROID) --no-daemon --no-build-cache --rerun-tasks -Pkotlin.incremental=false -Pkotlin.compiler.execution.strategy=in-process :app:assembleDebug

android-package: android-assemble ## Copy APK and SHA256SUMS into artifacts/android
	$(PYTHON) scripts/package_android.py

android-ci: ## Check, test and package the native Android application
	$(ANDROID) :app:assembleDebug :app:testDebugUnitTest :app:compileDebugAndroidTestKotlin :app:lintDebug :app:assembleRelease :app:lintRelease
	$(PYTHON) scripts/package_android.py

android-release: ## Build and verify signed universal and per-ABI release APKs (requires ANDROID signing environment)
	@test -n "$$ANDROID_KEYSTORE_PATH" -a -n "$$ANDROID_KEYSTORE_PASSWORD" -a -n "$$ANDROID_KEY_ALIAS" -a -n "$$ANDROID_KEY_PASSWORD" || (echo "Missing Android release signing configuration" >&2; exit 1)
	$(ANDROID) -Pwildstring.abiSplits=true :app:assembleRelease :app:lintRelease
	@for apk in frontend/android/app/build/outputs/apk/release/*.apk; do \
		"$(ANDROID_HOME)/build-tools/36.1.0/apksigner" verify --verbose --print-certs "$$apk"; \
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

.PHONY: clean
clean: ## Clean build artifacts
	rm -rf artifacts/*.noindex dist/ build/

scan: env ## Rescan the managed library; use SCAN_ARGS=--full to refresh all tags
	$(RUN) python -m wildstring.scan $(SCAN_ARGS)

import-music: env ## Copy and organize source music into the managed library, then scan
	$(RUN) python -m wildstring.import_music $(SCAN_ARGS)

upload-music: ## Upload a local folder or file via CLI (e.g. make upload-music TARGET=/path/to/music)
	@test -n "$(TARGET)" || (echo "Usage: make upload-music TARGET=/path/to/music [SERVER=http://127.0.0.1:$${WILDSTRING_PORT:-18780}]" >&2; exit 1)
	$(PYTHON) scripts/upload_music.py "$(TARGET)" $${SERVER:+--server "$$SERVER"}

admin: env ## Set/reset admin password interactively; revoke existing sessions
	$(RUN) python -m wildstring.admin

hooks-check: ## Check tracked and new project files
	$(RUN) python scripts/run_pre_commit.py

check: hooks-check ## Run pre-commit, including Ruff, security and Web checks

CODEQL_LANGS ?=

.PHONY: codeql-local
codeql-local: ## Run CodeQL locally with the CI query configuration
	python3 scripts/run_codeql_local.py $(if $(CODEQL_LANGS),--languages "$(CODEQL_LANGS)")

lint: ## Lint Python without modifying files
	$(RUN) ruff check --config backend/pyproject.toml backend scripts

format: ## Format Python and Web sources
	$(RUN) ruff format --config backend/pyproject.toml backend scripts
	npm --prefix frontend/web run format

format-check: ## Check formatting without modifying files
	$(RUN) ruff format --config backend/pyproject.toml --check backend scripts
	npm --prefix frontend/web run format:check

security: ## Scan Python application and maintenance scripts
	$(RUN) bandit -r backend/src scripts -ll -c backend/pyproject.toml

test: ## Run backend tests without external services (PYTEST_ARGS="-n auto" runs them in parallel)
	$(RUN) pytest -c backend/pyproject.toml backend/tests $(PYTEST_ARGS)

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

.PHONY: test-podcast-publishers test-publisher-web
test-podcast-publishers: ## Verify shared podcast publisher assignments and account isolation
	$(RUN) pytest -c backend/pyproject.toml backend/tests/test_podcast_publishers.py backend/tests/test_podcasts.py backend/tests/test_podcast_progress.py

test-publisher-web: build-web ## Verify publisher confirmation, correction and browsing on desktop
	$(PYTHON) scripts/web_suites.py $@ $(WEB_TEST_ARGS)

.PHONY: test-storage test-multiple-libraries test-libraries-web
test-storage: ## Verify safe managed-directory migrations and personal podcast resource collection
	$(RUN) pytest -c backend/pyproject.toml backend/tests/test_storage_resources.py

test-multiple-libraries: ## Verify grants, cross-library playlists, personal follows and shared cache retention
	$(RUN) pytest -c backend/pyproject.toml backend/tests/test_multiple_libraries.py backend/tests/test_storage_resources.py backend/tests/test_podcast_follows.py backend/tests/test_podcast_progress.py backend/tests/test_podcast_user_settings.py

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

audiobook-preview: build-web ## Run an isolated listener-only audiobook demo for Paseo
	$(RUN) python scripts/serve_audiobook_preview.py

web-test-server: ## Internal: serve a disposable library for browser tests
	$(RUN) python scripts/serve_web_tests.py

AI_TEST_ENV ?= .env.test.local
AI_TEST_PORT ?=
AI_TEST_RUN = $(RUN) $(if $(wildcard $(AI_TEST_ENV)),--env-file "$(AI_TEST_ENV)",--no-env-file)

.PHONY: test-ai-local test-ai-live
test-ai-local: build-web ## Start a persistent loopback test instance for manual AI checks
	@$(AI_TEST_RUN) python scripts/ai_test.py serve $(if $(AI_TEST_PORT),--port "$(AI_TEST_PORT)")

test-ai-live: ## Probe the configured AI model using a disposable test database
	@$(AI_TEST_RUN) python scripts/ai_test.py probe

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

shots: ## Capture screenshots through scripts/agent_shot.sh
	bash scripts/agent_shot.sh $(ARGS)

.PHONY: dependency-audit
dependency-audit: ## Audit complete Web and provider npm lockfiles, including build dependencies
	$(PYTHON) scripts/audit_web_dependencies.py
	npm --prefix plugins/node-runtime audit --audit-level=low

ci: check source-plugins dependency-audit test test-web test-podcast-web test-publisher-web test-libraries-web test-large-web test-browse-web test-catalog-web test-transcoding-web test-gdrive-web ## Run checks, backend tests, Web build and browser tests (install Chromium first)
	$(UV) lock --check --project backend

health: ## Check the locally configured API readiness
	$(RUN) python -m wildstring.healthcheck

docker-config: env ## Validate resolved Compose configuration
	$(DOCKER) config --quiet

docker-build: env ## Build backend image with the React Web UI
	$(DOCKER) build

docker-delta: ## Compare compressed layers (IMAGE=repository PREVIOUS=tag CURRENT=tag-or-digest)
	@$(PYTHON) scripts/docker_delta.py "$(IMAGE)" "$(PREVIOUS)" "$(CURRENT)"

docker-up: docker-build ## Build and start the local container; wait for health
	$(DOCKER) up -d --no-build --wait --wait-timeout 60

docker-test: env ## Run all backend tests with the container FFmpeg
	if [ "$(SKIP_RUNTIME_BUILD)" != "1" ]; then WILDSTRING_IMAGE=$(TEST_RUNTIME_IMAGE) $(DOCKER) build; fi
	docker build --target builder -f deploy/Dockerfile --build-arg HTTP_PROXY="$(DOCKER_HTTP_PROXY)" --build-arg HTTPS_PROXY="$(DOCKER_HTTPS_PROXY)" -t $(TEST_BUILDER_IMAGE) .
	WILDSTRING_TEST_RUNTIME_IMAGE=$(TEST_RUNTIME_IMAGE) WILDSTRING_TEST_BUILDER_IMAGE=$(TEST_BUILDER_IMAGE) WILDSTRING_TEST_IMAGE=$(TEST_IMAGE) $(DOCKER) -f deploy/compose.tests.yaml build tests
	WILDSTRING_TEST_RUNTIME_IMAGE=$(TEST_RUNTIME_IMAGE) WILDSTRING_TEST_BUILDER_IMAGE=$(TEST_BUILDER_IMAGE) WILDSTRING_TEST_IMAGE=$(TEST_IMAGE) $(DOCKER) -f deploy/compose.tests.yaml run --rm --no-deps tests

docker-pull: env ## Pull and run WILDSTRING_IMAGE configured in .env
	$(DOCKER) pull
	$(DOCKER) up -d --no-build --wait --wait-timeout 60

docker-down: env ## Stop the project; preserve its data volume
	$(DOCKER) down

docker-status: env ## Show project container status
	$(DOCKER) ps

docker-logs: env ## Follow application logs
	$(DOCKER) logs $(LOG_ARGS)

docker-smoke: env ## Verify HTTP, packaged Web, FFmpeg, UID and music mount
	$(DOCKER) exec -T api python -m wildstring.smokecheck

docker-scan: env ## Rescan the persistent managed library
	$(DOCKER) exec -T api python -m wildstring.scan $(SCAN_ARGS)

docker-import: env ## Import from the read-only source into the persistent managed library
	$(DOCKER) exec -T api python -m wildstring.import_music $(SCAN_ARGS)

docker-admin: env ## Set/reset the container administrator password interactively
	$(DOCKER) exec api python -m wildstring.admin

fingerprint-check: ## Check the optional native Chromaprint fingerprint tool
	fpcalc -version

.PHONY: mcp mcp-remote-smoke test-agent test-network
mcp: ## Run the stdio MCP bridge (URL and scoped token must be environment variables)
	@$(RUN) python -m wildstring.mcp_bridge

mcp-remote-smoke: ## Check a deployed Streamable HTTP MCP endpoint with a scoped token
	$(RUN) python scripts/mcp_remote_smoke.py

test-agent: ## Verify controlled tools, drafts, notifications, inspection and the real MCP protocol
	$(RUN) pytest -c backend/pyproject.toml backend/tests/test_agent*.py backend/tests/test_mcp*.py backend/tests/test_diagnostics.py backend/tests/test_task_notifications.py

test-network: ## Verify probes and production requests share actual proxy and model clients
	$(RUN) pytest -c backend/pyproject.toml backend/tests/test_outbound.py backend/tests/test_provider_network.py

.PHONY: test-research
test-research: ## Verify model protocols, live-search contracts, summaries and user-owned memories
	$(RUN) pytest -c backend/pyproject.toml backend/tests/test_agent_research.py

.PHONY: test-mcp-setup
test-mcp-setup: ## Check external-client MCP templates without credentials or external services
	node --experimental-strip-types --test frontend/web/tests/mcp-setup.node.mjs
