from pathlib import Path
import sys


def requirements(directory):
    wheels = {}
    for wheel in sorted(directory.glob('*.whl')):
        name, _, _, _, platform = wheel.stem.rsplit('-', 4)
        if platform != 'any' and platform != 'manylinux_2_39_x86_64':
            continue
        if name in wheels:
            raise ValueError(f'Multiple candidate wheels for {name}')
        wheels[name] = wheel
    if not {'ifed', 'ifed_server_abi'} <= wheels.keys():
        raise ValueError('Candidate SDK and server ABI wheels are required')
    return ''.join(f'{name.replace("_", "-")} @ {wheel.resolve().as_uri()}\n'
                   for name, wheel in wheels.items())


if __name__ == '__main__':
    print(requirements(Path(sys.argv[1])), end='')
