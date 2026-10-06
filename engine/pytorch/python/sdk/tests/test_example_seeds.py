import importlib.util
from pathlib import Path
import sys

import pytest
import torch

ROOT = Path(__file__).resolve().parents[5]


@pytest.mark.parametrize('relative,model_name', [
    ('pytorch-builder/iris.py', 'IrisNet'),
    ('pytorch-evaluate/iris.py', 'IrisNet'),
    ('pytorch-evaluate/binary.py', 'BinaryNet'),
    ('pytorch-client-optimizer/iris.py', 'IrisNet'),
    ('pytorch-custom-state/preferences.py', 'Policy'),
    ('pytorch-custom-state/state.py', 'KTOModel'),
])
def test_example_initial_weights_do_not_depend_on_previous_rng_use(relative, model_name, monkeypatch):
    path = ROOT / 'examples' / relative
    name = '_seed_example_' + relative.replace('/', '_').replace('.', '_')
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    monkeypatch.setitem(sys.modules, name, module)
    monkeypatch.syspath_prepend(str(path.parent))
    spec.loader.exec_module(module)
    model = getattr(module, model_name)
    torch.manual_seed(1)
    first = model().state_dict()
    torch.manual_seed(7)
    torch.rand(100)
    second = model().state_dict()
    assert first.keys() == second.keys()
    assert first
    for name in first:
        assert torch.equal(first[name], second[name]), name
