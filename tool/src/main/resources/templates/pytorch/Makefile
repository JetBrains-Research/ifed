.PHONY: sync play remote

sync:
	uv sync

play:
	uv run python plan.py --server local

remote:
	@test -n "$(IFED_SERVER)" || { echo "Set IFED_SERVER to a server URL" >&2; exit 1; }
	uv run python plan.py --server "$(IFED_SERVER)"
