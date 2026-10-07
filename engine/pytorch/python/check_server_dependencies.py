import ast
from pathlib import Path
import re
import tomllib

ROOT = Path(__file__).resolve().parents[3]
ABI = Path('engine/pytorch/python/abi/server/src/ifed_server_abi/__init__.py')
PROJECT = Path('engine/pytorch/server/src/main/resources/pyproject.toml')


def normalized(name):
    return re.sub(r'[-_.]+', '-', name).lower()


def check(root=ROOT):
    tree = ast.parse((root / ABI).read_text())
    assignments = [node for node in tree.body if isinstance(node, ast.Assign)
                   and any(isinstance(target, ast.Name) and target.id == 'BY_REFERENCE'
                           for target in node.targets)]
    if len(assignments) != 1:
        raise ValueError(f'{ABI}: expected one BY_REFERENCE assignment')
    value = assignments[0].value
    if (not isinstance(value, ast.Call) or not isinstance(value.func, ast.Name)
            or value.func.id != 'frozenset' or len(value.args) != 1 or value.keywords):
        raise ValueError(f'{ABI}: BY_REFERENCE must be a literal frozenset')
    promised = {normalized(name) for name in ast.literal_eval(value.args[0])}
    dependencies = tomllib.loads((root / PROJECT).read_text())['project']['dependencies']
    installed = set()
    for dependency in dependencies:
        match = re.fullmatch(r'([A-Za-z0-9_.-]+)==[^;\s]+', dependency)
        if not match:
            raise ValueError(f'{PROJECT}: expected an unconditional exact dependency: {dependency}')
        installed.add(normalized(match[1]))
    if installed != promised:
        raise ValueError(f'{PROJECT}: BY_REFERENCE dependency mismatch; '
                         f'missing={sorted(promised - installed)}, extra={sorted(installed - promised)}')


if __name__ == '__main__':
    check()
