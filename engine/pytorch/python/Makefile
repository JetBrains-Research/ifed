PLAYGROUND := playground
OUTPUT := $(PLAYGROUND)/.build
REPO_ROOT := $(realpath ../../..)
DIST := dist
VERSION := $(shell cat VERSION)
# Pure-python packages: one platform-independent wheel each.
PURE_PACKAGES := sdk compiler server agent player
# ifed-native bundles the per-platform C++ bridge, so it ships one wheel per platform.
NATIVE_WHEEL_DOCKERFILE := Dockerfile.native-wheel
PYPI_URL := https://packages.jetbrains.team/pypi/p/fed/python/legacy/
export IFED_BRIDGE_PATH := $(REPO_ROOT)/engine/pytorch/agent/build/native-libs
AGENT_DIR := $(REPO_ROOT)/engine/pytorch/agent
PIP_BUILD_DIR := $(AGENT_DIR)/build/cmake-build-pip
TOKENIZERS_SRC := $(AGENT_DIR)/build/cmake-build/_deps/tokenizers_cpp-src

.PHONY: sync compile play test clean clean-dist build-native wheels-pure wheel-native-host wheels-native-linux wheels publish

sync:
	uv sync --all-packages

# playground
compile:
	uv run python -m ifed_compiler $(PLAYGROUND) $(OUTPUT)

play:
	uv run python $(PLAYGROUND)/main.py

clean:
	rm -rf $(OUTPUT)

# testing — native lane: missing bridge must RED the P4 custom-class guards, not silently skip
test:
	IFED_REQUIRE_NATIVE_GUARDS=1 uv run python -m pytest sdk/tests compiler/tests server/tests diag-task/plan.py scaffold-task/plan.py -v

canonize:
	uv run python compiler/tests/canonize.py

# re-baseline the custom-class ABI from the live registry; needs build-native first
update-abi:
	uv run python compiler/tests/update_abi.py

# packaging
stamp-version:
	@for f in $(REPO_ROOT)/engine/pytorch/server/src/main/resources/pyproject.toml \
	          $(REPO_ROOT)/examples/pytorch-*/pyproject.toml \
	          */pyproject.toml \
	          ; do \
		sed -i '' -E 's/(ifed-[a-z-]+)==[0-9.]+/\1=='"$(VERSION)"'/g' $$f; \
	done

build-native:
	$(REPO_ROOT)/gradlew -p $(REPO_ROOT) --console=plain :engine:pytorch:agent:copyLibtorchDeps --no-configuration-cache
	@# ifed_native does `import torch` (pip wheel) then ctypes.CDLL(play dylib); rebuild the play dylib against pip torch so its ABI matches (the gradle step built it against the downloaded libtorch-zip).
	set -e; \
	PIP="$$(uv run python -c 'import torch; print(torch.utils.cmake_prefix_path)')"; \
	EXT=$$([ "$$(uname)" = Darwin ] && echo dylib || echo so); \
	REUSE_TOK=""; if [ -d "$(TOKENIZERS_SRC)" ]; then REUSE_TOK="-DFETCHCONTENT_SOURCE_DIR_TOKENIZERS_CPP=$(TOKENIZERS_SRC)"; fi; \
	cmake -B $(PIP_BUILD_DIR) -S $(AGENT_DIR) -DCMAKE_PREFIX_PATH="$$PIP" -DCMAKE_BUILD_TYPE=Release $$REUSE_TOK; \
	cmake --build $(PIP_BUILD_DIR) --target pytorch_agent_bridge_play -j; \
	cp $(PIP_BUILD_DIR)/libpytorch_agent_bridge_play-*.$$EXT $(IFED_BRIDGE_PATH)/

# Pure-python wheels — platform-independent, built once.
wheels-pure: stamp-version
	@mkdir -p $(DIST)
	@for pkg in $(PURE_PACKAGES); do uv build $$pkg --out-dir $(DIST); done

# ifed-native wheel for the host platform (the only way to produce a macOS wheel).
wheel-native-host: stamp-version build-native
	@mkdir -p $(DIST)
	uv build native --out-dir $(DIST)

# ifed-native wheels for linux x86_64 and aarch64. Docker layer caching keys on the
# native layer only, so unchanged C++/native sources reuse the cached wheel.
wheels-native-linux: stamp-version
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
ifndef UV_PUBLISH_USERNAME
	$(error UV_PUBLISH_USERNAME is not set)
endif
ifndef UV_PUBLISH_PASSWORD
	$(error UV_PUBLISH_PASSWORD is not set)
endif
	uv run twine upload $(DIST)/* --repository-url $(PYPI_URL) --username $(UV_PUBLISH_USERNAME) --password $(UV_PUBLISH_PASSWORD)
