BUILD := playground/.build

.PHONY: sync compile run test clean

sync:
	uv sync --all-packages

compile:
	@mkdir -p $(BUILD)
	uv run python -m ifed_compiler playground/plan.py $(BUILD)/model.pt $(BUILD)/model_class.txt \
		--extract-config $(BUILD)/config.json

run:
	uv run python playground/plan.py

test:
	uv run python -m pytest sdk/tests compiler/tests server-runtime/tests -v

canonize:
	uv run python compiler/tests/canonize.py

clean:
	find $(BUILD) -mindepth 1 ! -name .gitkeep -delete
