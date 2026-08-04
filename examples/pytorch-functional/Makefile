# Design preview: ../../docs/dev/functional-sdk-design.md
# This example is a client program, not a task directory, so the targets run
# main.py rather than `ifed task run .`. There is no `simulate` target: simulation
# spawns a local stack rather than exposing an endpoint a client can point at.
.PHONY: play stgn prod

play:
	uv run python main.py play

stgn:
	uv run python main.py stgn

prod:
	uv run python main.py prod
