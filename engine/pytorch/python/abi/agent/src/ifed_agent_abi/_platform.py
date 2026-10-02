import platform


def bridge_library_name() -> str:
  system, machine = platform.system(), platform.machine().lower()
  machine = {'arm64': 'aarch64', 'amd64': 'x86_64'}.get(machine, machine)
  names = {
    ('Darwin', 'aarch64'): 'libpytorch_agent_bridge_play-osx-aarch64.dylib',
    ('Linux', 'x86_64'): 'libpytorch_agent_bridge_play-linux-x86_64.so',
    ('Linux', 'aarch64'): 'libpytorch_agent_bridge_play-linux-aarch64.so',
  }
  try:
    return names[system, machine]
  except KeyError:
    raise RuntimeError(f'Unsupported platform for ifed-agent-abi: {system} {machine}') from None
