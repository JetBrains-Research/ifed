"""Dependency ordering rejects cycles and accepts shared dependencies."""

import pytest

from ifed.compiler.plan import _topo_sort


@pytest.mark.parametrize("dependencies, cycle", [
  ({"a": ["a"]}, "a -> a"),
  ({"a": ["b"], "b": ["a"]}, "a -> b -> a"),
  ({"root": ["a"], "a": ["b"], "b": ["c"], "c": ["a"]}, "a -> b -> c -> a"),
  ({"independent": [], "a": ["b"], "b": ["a"]}, "a -> b -> a"),
])
def test_cycles_report_the_dependency_path(dependencies, cycle):
  items = {key: object() for key in dependencies}

  with pytest.raises(ValueError) as exc:
    _topo_sort(items, dependencies.__getitem__)

  assert str(exc.value) == f"Circular dependency detected: {cycle}"


def test_shared_dependencies_are_ordered_once_before_their_dependents():
  dependencies = {"root": ["left", "right"], "left": ["shared"], "right": ["shared"], "shared": []}
  items = {key: object() for key in dependencies}

  assert _topo_sort(items, dependencies.__getitem__) == [
    items["shared"], items["left"], items["right"], items["root"],
  ]


def test_external_dependencies_are_ignored():
  assert _topo_sort({"a": "value"}, lambda key: ["external"]) == ["value"]


def test_empty_input():
  assert _topo_sort({}, lambda key: []) == []


def test_cycles_can_be_recorded_without_rejecting_the_order():
  dependencies = {"a": ["b"], "b": ["a"], "c": ["d"], "d": ["c"]}
  items = {key: object() for key in dependencies}
  cycles = []

  ordered = _topo_sort(items, dependencies.__getitem__, cycles=cycles)

  assert cycles == [["a", "b", "a"], ["c", "d", "c"]]
  assert ordered == [items["b"], items["a"], items["d"], items["c"]]
