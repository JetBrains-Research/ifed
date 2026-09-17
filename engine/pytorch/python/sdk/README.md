# IFED SDK

The IFED SDK provides Python APIs for authoring federated learning tasks with
PyTorch. It includes dataset definitions, plan builders, training strategies,
metrics, a plan compiler, and a local player for running federated computations.

Task code uses `import ifed`. The SDK depends on `ifed-agent-abi` for the native
agent runtime and `ifed-server-abi` for server plan execution.
