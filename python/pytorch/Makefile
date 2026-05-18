BUILD := playground/.build

.PHONY: sync compile run test clean

sync:
	uv sync --all-packages

# playground
compile:
	@mkdir -p $(BUILD)
	uv run python -m ifed_compiler playground/plan.py $(BUILD)/model.pt $(BUILD)/model_class.txt \
		--extract-config $(BUILD)/config.json

play:
	uv run python -m ifed_simulator playground/plan.py --work-dir $(BUILD)

clean:
	find $(BUILD) -mindepth 1 ! -name .gitkeep -delete

# testing
test:
	uv run python -m pytest sdk/tests compiler/tests runtime/server/tests -v

canonize:
	uv run python compiler/tests/canonize.py

# packaging
DIST := dist
PACKAGES := sdk compiler runtime/server runtime/agent simulator

wheels:
	@rm -rf $(DIST)
	@mkdir -p $(DIST)
	@for pkg in $(PACKAGES); do uv build $$pkg --out-dir $(DIST); done

publish: wheels
	uv publish $(DIST)/*

