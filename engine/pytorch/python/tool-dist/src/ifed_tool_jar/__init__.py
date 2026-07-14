"""Packaging shim: ships the IFED tool fat JAR as package data.

The JAR itself is placed next to this module at build time (hatchling
force-include of ``tool/build/libs/tool-<version>-all.jar``). The SDK resolves it
via ``importlib.resources`` when starting a local :class:`ifed.Simulation`.
Install with ``ifed-sdk[simulation]``.
"""
