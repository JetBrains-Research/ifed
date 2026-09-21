# Sessions and client-side optimization

`ifed.session` gives the script control over each round. A `FedSgd` override returns averaged gradients, and client-side `torch.optim.Adam` updates the weights. The loop can stop when the gradient norm is small. It loads the final weights into the network and saves `model.pt`.

## Run

From this directory:

```bash
uv sync
./setup.sh
uv run python iris.py local
```

For a local server and two agents:

```bash
./run.sh simulation
```

For an existing federation, pass `stgn`, `prod`, or a server URL in place of `local`. Its agents must provide the declared datasets. `IFED_POPULATION` defaults to `/hive`.
