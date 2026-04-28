# Architecture

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Architecture

## Bird's-eye view

<img src="../images/arch.jpg" alt="Architecture diagram" width="900">

IFED is a federation of Temporal-backed JVM services plus a CLI client.

## Core services

| Service           | Module             | Responsibility                                                                         |
|-------------------|--------------------|----------------------------------------------------------------------------------------|
| **Driver**        | [`driver/`](../../driver/)         | Owns `FederatedTaskWorkflow` and `FederatedIterationWorkflow`. Drives task lifecycle, reports results. |
| **Assigner**      | [`assigner/`](../../assigner/)     | Matches agents to iterations via Temporal search attributes (`POPULATION`, `ASSIGNABLE`). Runs an in-process `AssignmentPoller` + `AgentRegistry` (no per-agent Temporal workflow). |
| **Executor**      | [`executor/`](../../executor/)     | Runs Temporal activities for `init`/`prepare`/`aggregate`/`finalize`. Delegates to engine factories. |
| **Engine**        | [`engine/`](../../engine/)         | Computation backends behind `ServerEngine`/`AgentEngine` interfaces.                  |
| **Agent**         | [`agent/`](../../agent/)           | `AgentRuntime` (task execution loop) and `AgentHive` (multi-agent spawner).            |
| **Tool**          | [`tool/`](../../tool/)             | The `ifed` CLI.                                                                         |
| **Artifact storage** | [`artifactStorage/`](../../artifactStorage/) | Plan and state persistence (Gcs / Fs / Http backends).                  |
| **API gateway**   | [`api-gate/`](../../api-gate/)     | Traefik front, oauth-forward / oauth-bearer / oauth-apikey for routing.                |
| **Temporal**      | [`temporal/`](../../temporal/)     | Self-hosted Temporal cluster (TLS).                                                    |

## Iteration dataflow

<img src="../images/dataflow.jpg" alt="Iteration dataflow" width="700">

The task runs N iterations, each cycling through prepare → federate → aggregate → finalize. See [concepts](../concepts.md) for the user-visible model and [workflows](workflows.md) for the Temporal-level orchestration.

## Topology

<img src="../images/topology.jpg" alt="Dev/docker topology" width="600">


Services run in two environments:

- **`docker`** — services communicate over the Docker internal network (`config.docker.env`).
- **`dev`** — services run locally OR run in Docker but communicate with external endpoints (`config.dev.env`).

For staging/production, services run on Kubernetes via Helm charts (`{service}/stgn/`, `{service}/prod/`).

## See also

- [Workflows](workflows.md) — Temporal-level orchestration.
- [Engine factories](engine-factories.md) — how engines are instantiated.
- [Sandbox](sandbox.md) — process isolation for engine workers.
- [Ports](ports.md) — port plan across docker/dev/k8s.
- [Module conventions](module-conventions.md) — service module tree layout.
