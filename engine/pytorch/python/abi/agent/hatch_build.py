import os, platform, sysconfig
from pathlib import Path
from hatchling.builders.hooks.plugin.interface import BuildHookInterface

def _bridge_lib_name() -> str:
    system = platform.system()
    machine = platform.machine()
    if system == "Darwin":
        return "libpytorch_agent_bridge_play-osx-aarch64.dylib"
    if system == "Linux":
        arch = "x86_64" if machine in ("x86_64", "amd64") else machine
        return f"libpytorch_agent_bridge_play-linux-{arch}.so"
    raise RuntimeError(f"Unsupported platform for ifed-agent-abi: {system} {machine}")

class CustomBuildHook(BuildHookInterface):
    PLUGIN_NAME = "custom"

    def initialize(self, version, build_data):
        # Editable installs resolve the bridge at run time, so they carry no payload.
        if version == "editable":
            return
        repo_root = Path(self.root) / "../../../../.."
        native_libs = repo_root / "engine/pytorch/agent/build/native-libs"
        # Empty (not just unset) IFED_BRIDGE_PATH falls back to the default build output.
        bridge = os.environ.get("IFED_BRIDGE_PATH") or str(native_libs)
        libname = _bridge_lib_name()
        lib = os.path.join(bridge, libname)
        # Included from the build dir rather than copied into src/: any other writer of the
        # source tree races this one, and `raise` (not `assert`) survives -O.
        if not os.path.isfile(lib):
            raise RuntimeError(f"bridge lib not found: {lib}")
        build_data["force_include"][lib] = f"ifed_agent_abi/_native/{libname}"
        # The bridge is loaded via ctypes, so it's Python-version agnostic but
        # platform specific: tag the wheel py3-none-<platform>, not the CPython ABI.
        plat = sysconfig.get_platform().replace("-", "_").replace(".", "_")
        build_data["pure_python"] = False
        build_data["tag"] = f"py3-none-{plat}"
