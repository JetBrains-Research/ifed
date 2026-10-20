# Sessions and client-side optimization

`ifed.session` gives the script control over each iteration. A `FedSgd` override returns averaged gradients, and client-side `torch.optim.Adam` updates the weights. The loop can stop when the gradient norm is small. It loads the final weights into the network and saves `model.pt`.

## Run

From this directory:

```bash
uv sync
./setup.sh
uv run python iris.py --server local
```

For a local simulation:

```bash
./run.sh simulation
```

For an existing federation, pass a server URL in place of `local`. Its agents must provide the declared datasets. `IFED_POPULATION` defaults to `/hive`.


## Attach and continue

```bash
uv run python iris.py --server https://ifed.example.org --iterations 1 --no-cancel-on-exit
# Copy the printed task ID, then continue to a total of three successful iterations:
uv run python iris.py --server https://ifed.example.org --attach-to TASK_ID --iterations 3
```

`--no-cancel-on-exit` leaves the remote session open, including when waiting is interrupted.
Normal exit after the last successful step completes the remote task. Exceptions leaving the session block cancel it.
The script builds its local plan and passes `attach_to` to `ifed.session`. Attachment uses
that plan to decode state and follows an in-flight iteration before starting the next.
The remote task keeps its submitted plan.
`--iterations` is the total desired successful iteration count. The attached run closes the session
when it exits unless `--no-cancel-on-exit` is supplied again. A failed or cancelled latest iteration
is reported by `result()`; the SDK permits a subsequent `step()` to retry from the last success.
The server must include the attachment endpoint. Local execution does not support attachment.

The script atomically saves weights, Adam state, applied iteration, and task ID in `client-state.pt`.
Keep that file when restarting, or pass `--state PATH` on both runs. The server stores
aggregated gradients; it cannot recover Python's optimizer state. On attachment the script
applies a recovered gradient only if that iteration has not already been applied to the saved state.
