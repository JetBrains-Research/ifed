import os, runpy, subprocess, sys, sysconfig
from pathlib import Path
from hatchling.builders.hooks.plugin.interface import BuildHookInterface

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
        generator = repo_root / "engine/pytorch/agent/generate_bindings.py"
        if generator.is_file():
            subprocess.run([sys.executable, str(generator), "--check"], check=True)
        platform_module = Path(self.root) / "src/ifed_agent_abi/_platform.py"
        libname = runpy.run_path(str(platform_module))["bridge_library_name"]()
        lib = os.path.join(bridge, libname)
        # Included from the build dir rather than copied into src/: any other writer of the
        # source tree races this one, and `raise` (not `assert`) survives -O.
        if not os.path.isfile(lib):
            raise RuntimeError(f"bridge lib not found: {lib}")
        build_data["force_include"][lib] = f"ifed_agent_abi/_native/{libname}"
        notices = Path(self.root) / "THIRD_PARTY_NOTICES.txt"
        if not notices.is_file():
            raise RuntimeError(f"native notices not found: {notices}")
        build_data["force_include"][str(notices)] = "ifed_agent_abi/THIRD_PARTY_NOTICES.txt"
        # The bridge is loaded via ctypes, so it's Python-version agnostic but
        # platform specific: tag the wheel py3-none-<platform>, not the CPython ABI.
        if sys.platform == "darwin":
            plat = "macosx_11_0_arm64"
        else:
            plat = sysconfig.get_platform().replace("-", "_").replace(".", "_")
        build_data["pure_python"] = False
        build_data["tag"] = f"py3-none-{plat}"
