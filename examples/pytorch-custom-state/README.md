# Custom state and frozen references

`state.py` explicitly supplies a model and four callbacks to `ifed.Plan`. The KTO-inspired toy model generates synthetic unpaired preferences. Agents upload label counts; aggregation sums counts and averages model parameters. The next prepare phase broadcasts a class-balance coefficient and resets counts. Reference weights pass through `InterState` unchanged.

`preferences.py` contains small DPO and reward-with-KL (DRPO) loss variants sharing one ordinary network and builder. Iris labels stand in for preferences; these demonstrate SDK composition, not production language-model alignment. All three recipes execute in the test matrix.

## Run

From this directory:

```bash
uv sync
./setup.sh
uv run python main.py local
```

For a local server and two agents:

```bash
./run.sh simulation
```

For an existing federation, pass `stgn`, `prod`, or a server URL in place of `local`. Its agents must provide the declared datasets. `IFED_POPULATION` defaults to `/hive`.

Counts and broadcast coefficients are trainable parameter slots because only trainable parameters travel in the model state. The loss detaches coefficients so the optimizer does not update them. Buffers and frozen parameters stay agent-local unless callbacks explicitly carry them.

For remote task attachment, see the [builder example](../pytorch-builder/README.md#attach-to-a-remote-task) and [session example](../pytorch-text-session/README.md#attach-and-continue).
