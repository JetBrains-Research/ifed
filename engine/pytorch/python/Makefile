BUILD := playground/.build
REPO_ROOT := $(realpath ../../..)

.PHONY: sync compile run test clean

sync:
	uv sync --all-packages

# playground
compile:
	@mkdir -p $(BUILD)
	uv run python -m ifed_compiler playground/plan.py $(BUILD)/model.pt $(BUILD)/model_class.txt \
		--extract-config $(BUILD)/config.json

play:
	uv run python playground/plan.py

clean:
	find $(BUILD) -mindepth 1 ! -name .gitkeep -delete

# testing
test:
	uv run python -m pytest sdk/tests compiler/tests runtime/server/tests templates/tests -v

canonize:
	uv run python compiler/tests/canonize.py

# packaging
DIST := dist
VERSION := $(shell cat VERSION)
PACKAGES := sdk compiler runtime/server runtime/agent player

stamp-version:
	@sed -i '' 's/^version = .*/version = "$(VERSION)"/' runtime/agent/pyproject.toml
	@for f in $(REPO_ROOT)/engine/pytorch/server/src/main/resources/pyproject.toml \
	          $(REPO_ROOT)/examples/pytorch-*/pyproject.toml; do \
		sed -i '' \
			-e 's/ifed-pytorch-sdk==[0-9.]*/ifed-pytorch-sdk==$(VERSION)/g' \
			-e 's/ifed-pytorch-player==[0-9.]*/ifed-pytorch-player==$(VERSION)/g' \
			-e 's/ifed-pytorch-compiler==[0-9.]*/ifed-pytorch-compiler==$(VERSION)/g' \
			-e 's/ifed-pytorch-server-runtime==[0-9.]*/ifed-pytorch-server-runtime==$(VERSION)/g' \
			-e 's/ifed-pytorch-agent-runtime==[0-9.]*/ifed-pytorch-agent-runtime==$(VERSION)/g' \
			"$$f"; \
	done

wheels: stamp-version
	@rm -rf $(DIST)
	@mkdir -p $(DIST)
	@for pkg in $(PACKAGES); do uv build $$pkg --out-dir $(DIST); done

PYPI_URL := https://packages.jetbrains.team/pypi/p/fed/python/legacy/

publish: wheels
ifndef UV_PUBLISH_USERNAME
	$(error UV_PUBLISH_USERNAME is not set)
endif
ifndef UV_PUBLISH_PASSWORD
	$(error UV_PUBLISH_PASSWORD is not set)
endif
	uv run twine upload $(DIST)/* --repository-url $(PYPI_URL) --username $(UV_PUBLISH_USERNAME) --password $(UV_PUBLISH_PASSWORD)

