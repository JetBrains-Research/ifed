# PyTorch Federated Task

This directory contains a federated learning task using the IFED PyTorch engine.

## File Structure

| File             | Purpose                                                        |
|------------------|----------------------------------------------------------------|
| `plan.py`        | Model definition + server-side federated callbacks             |
| `task.yaml`      | Task configuration (population, iterations, policies)          |
| `simulation.yaml`    | Simulation agents configuration                                |
| `pyproject.toml` | Python project metadata and dependencies (for IDE support)     |

## How It Works

### Server Side (Python)

The server-side logic runs in embedded CPython within the IFED executor process.
You define four callbacks in `plan.py`:

- **`init()`** — Return the initial global model state (safetensors bytes)
- **`prepare(server_state, agent_count)`** — Split state into per-agent payloads
- **`aggregate(server_state, agent_states)`** — Combine agent contributions (FedAvg)
- **`finalize(server_state, iteration, total_iterations)`** — Post-iteration hook

### Agent Side (C++ libtorch)

Agent training runs in a sandboxed C++ process using libtorch for maximum
performance and isolation. Training parameters in `task.yaml` control:

- **`optimizer`** — Type and hyperparameters (`SGD`, `Adam`, `AdamW`)
- **`loss`** — Loss function name (any `torch.nn` loss)
- **`local_epochs`** — Number of local training epochs per iteration
- **`batch_size`** — Mini-batch size
- **`datasets`** — Dataset schema (field names and types)

## Quick Start

```bash
# Test the plan locally
ifed test <task-name>

# Run in simulated environment
ifed task run <task-name>

# Run against a remote server
ifed task run <task-name> --server URL
```

## Model Requirements

- Define exactly **one** `nn.Module` subclass in `plan.py`
- The model must be **TorchScript-compatible** (`torch.jit.script`)
- Use only TorchScript-supported operations in `forward()`

## Dataset Schema

Define your dataset schema in `task.yaml` under `datasets:`. Each dataset specifies:

- `schema` — Map of field names to types (e.g., `sepal_length: float32`, `species: int64`)
- `input` — Input field name(s) from schema (string or list)
- `target` — Target field name from schema

The default template uses the Iris dataset with four float input features and an integer class label.

Supported types: `float32`, `float64`, `int32`, `int64`, with optional shape suffix (e.g., `float32[28,28]`).

## Documentation

- [IFED README](https://github.com/JetBrains-Research/ifed/blob/main/README.md)
- [PyTorch TorchScript](https://pytorch.org/docs/stable/jit.html)
- [safetensors](https://huggingface.co/docs/safetensors/)
