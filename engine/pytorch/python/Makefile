PLAYGROUND := playground
OUTPUT := $(PLAYGROUND)/.build
REPO_ROOT := $(realpath ../../..)
DIST := dist
VERSION := $(shell cat VERSION)
# Pure-python packages: one platform-independent wheel each.
PURE_PACKAGES := abi/server sdk
# The one package pinned to VERSION; both ABIs carry their own.
STAMPED := ifed-sdk
# ifed-agent-abi bundles the per-platform C++ bridge, so it ships one wheel per platform.
NATIVE_WHEEL_DOCKERFILE := Dockerfile.native-wheel
PYPI_URL := https://packages.jetbrains.team/pypi/p/fed/python/legacy/
export IFED_BRIDGE_PATH := $(REPO_ROOT)/engine/pytorch/agent/build/native-libs
# sdk tests read it as a fixture; it is gitignored, so a fresh checkout has to fetch it.
IRIS_PARQUET := $(REPO_ROOT)/examples/pytorch-builder/iris.parquet

.PHONY: check-torch-versions sync compile play test test-tokenizers test-wheels clean clean-dist build-native wheels-pure wheel-agent-abi wheel-native-host wheels-native-linux wheels publish publish-dist

sync: check-torch-versions
	uv sync --all-packages

check-torch-versions:
	uv run --no-project --python 3.13 python check_torch_versions.py

# playground
compile:
	uv run python -m ifed.compiler $(PLAYGROUND) $(OUTPUT)

play:
	uv run python $(PLAYGROUND)/main.py

clean:
	rm -rf $(OUTPUT)

# testing
test: $(IRIS_PARQUET)
	uv run python -m pytest sdk/tests diag-task/plan.py scaffold-task/plan.py -v

test-tokenizers:
	CARGO_TARGET_DIR=$(REPO_ROOT)/engine/pytorch/agent/build/tokenizers-test cargo test --locked --manifest-path $(REPO_ROOT)/engine/pytorch/agent/src/main/rust/Cargo.toml

.PHONY: test-dataset-sanitizers
test-dataset-sanitizers:
	cmake -S $(REPO_ROOT)/engine/pytorch/agent -B $(REPO_ROOT)/engine/pytorch/agent/build/dataset-sanitizers -DIFED_DATASET_SANITIZERS=ON -DCMAKE_BUILD_TYPE=Debug -DCMAKE_PREFIX_PATH="$$(uv run python -c 'import torch; print(torch.utils.cmake_prefix_path)')"
	cmake --build $(REPO_ROOT)/engine/pytorch/agent/build/dataset-sanitizers --target dataset_validation_test jni_boundary_test -j $${IFED_CMAKE_JOBS:-2}
	ctest --test-dir $(REPO_ROOT)/engine/pytorch/agent/build/dataset-sanitizers --output-on-failure
	$(REPO_ROOT)/engine/pytorch/agent/build/dataset-sanitizers/tests/jni_boundary_test

test-wheels:
	bash test-wheels.sh "$(DIST)"

$(IRIS_PARQUET):
	$(REPO_ROOT)/examples/pytorch-builder/setup.sh

canonize:
	uv run python sdk/tests/canonize.py

# packaging
stamp-version:
	@for f in $(REPO_ROOT)/engine/pytorch/server/src/main/resources/pyproject.toml \
	          $(REPO_ROOT)/examples/pytorch-*/pyproject.toml \
	          $(REPO_ROOT)/examples/pytorch-*/*/pyproject.toml \
	          */pyproject.toml \
	          ; do \
		[ -f "$$f" ] || continue; \
		sed -E 's/($(STAMPED))==[0-9.]+/\1=='"$(VERSION)"'/g' "$$f" > "$$f.tmp" && mv "$$f.tmp" "$$f"; \
	done

build-native:
	$(REPO_ROOT)/gradlew -p $(REPO_ROOT) --console=plain :engine:pytorch:agent:copyLibtorchDeps --no-configuration-cache

# Pure-python wheels — platform-independent, built once.
wheels-pure: check-torch-versions stamp-version
	@mkdir -p $(DIST)
	@for pkg in $(PURE_PACKAGES); do uv build $$pkg --out-dir $(DIST); done
	@uv cache clean $(STAMPED) ifed-server-abi >/dev/null  # a rebuilt wheel keeps its version

# The wheel build alone. Gradle calls this directly: it already built the native libs, and
# build-native would shell back into gradle and deadlock on the project lock.
wheel-agent-abi: check-torch-versions
	@mkdir -p $(DIST)
	uv build abi/agent --out-dir $(DIST)
	@uv cache clean ifed-agent-abi >/dev/null  # a bridge rebuild keeps the abi version

# ifed-agent-abi wheel for the host platform (the only way to produce a macOS wheel).
wheel-native-host: stamp-version build-native
	@$(MAKE) wheel-agent-abi

# ifed-agent-abi wheels for linux x86_64 and aarch64. Docker layer caching keys on the
# native layer only, so unchanged C++/native sources reuse the cached wheel.
wheels-native-linux: check-torch-versions stamp-version
	@mkdir -p $(DIST)
	docker buildx build --platform linux/amd64 -f $(NATIVE_WHEEL_DOCKERFILE) \
		--output type=local,dest=$(DIST) $(REPO_ROOT)
	docker buildx build --platform linux/arm64 -f $(NATIVE_WHEEL_DOCKERFILE) \
		--output type=local,dest=$(DIST) $(REPO_ROOT)

# All wheels for all platforms. Run on macOS to also produce the macOS wheel
# (Docker covers the two linux arches; macOS cannot be cross-built in a container).
wheels: clean-dist wheels-pure wheel-native-host wheels-native-linux

clean-dist:
	@rm -rf $(DIST)
	@mkdir -p $(DIST)

publish: wheels
	$(MAKE) publish-dist

# Uploads whatever dist holds; --skip-existing because a build target covers every package it
# owns, so dist can carry a version the index already has (see deploy.sh).
publish-dist:
ifndef UV_PUBLISH_USERNAME
	$(error UV_PUBLISH_USERNAME is not set)
endif
ifndef UV_PUBLISH_PASSWORD
	$(error UV_PUBLISH_PASSWORD is not set)
endif
	@TWINE_USERNAME="$(UV_PUBLISH_USERNAME)" TWINE_PASSWORD="$(UV_PUBLISH_PASSWORD)" \
	  uv tool run --from 'twine>=5.0,<6' twine upload --skip-existing $(DIST)/* --repository-url $(PYPI_URL)
