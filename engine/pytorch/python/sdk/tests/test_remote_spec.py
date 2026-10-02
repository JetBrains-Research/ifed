
import pytest

from ifed.remote import _spec
from ifed.task import FederatedDataset

MAX = 2147483647


@pytest.mark.parametrize("backend", ["cuda", "mps"])
def test_explicit_backend_requires_gpu(backend):
  assert _spec.requirements(gpu_device=backend) == {"gpu": True, "gpuDevice": backend}


@pytest.mark.parametrize("options", [{"gpu_device": "cpu"}, {"gpu_device": "metal"},
                                     {"gpu_device": "mps", "gpu": False}])
def test_invalid_backend_requirements_fail(options):
  with pytest.raises(ValueError, match="gpu_device"):
    _spec.requirements(**options)


def _v(major, minor, patch):
  return {"major": major, "minor": minor, "patch": patch}


# --- version_range(): every form in population.VersionRange.of's KDoc ---

def test_version_range_star_covers_the_full_range():
  assert _spec.version_range("*") == {"min": _v(0, 0, 0), "max": _v(MAX, MAX, MAX)}


def test_version_range_wildcard_major_only():
  assert _spec.version_range("1.*") == {"min": _v(1, 0, 0), "max": _v(1, MAX, MAX)}


def test_version_range_wildcard_minor_and_patch_explicit_form_matches_short_form():
  assert _spec.version_range("1.*.*") == _spec.version_range("1.*")


def test_version_range_wildcard_patch_only():
  assert _spec.version_range("1.2.*") == {"min": _v(1, 2, 0), "max": _v(1, 2, MAX)}


def test_version_range_exact_version():
  assert _spec.version_range("1.2.3") == {"min": _v(1, 2, 3), "max": _v(1, 2, 3)}


def test_version_range_open_ended_min_only():
  assert _spec.version_range("1.2.3..") == {"min": _v(1, 2, 3), "max": _v(MAX, MAX, MAX)}


def test_version_range_open_ended_from_the_beginning():
  assert _spec.version_range("..1.2.3") == {"min": _v(0, 0, 0), "max": _v(1, 2, 3)}


def test_version_range_explicit_min_and_max():
  assert _spec.version_range("1.2.3..4.5.6") == {"min": _v(1, 2, 3), "max": _v(4, 5, 6)}


def test_version_range_wildcard_on_the_min_side_of_a_range():
  assert _spec.version_range("1.2.*..1.5.8") == {"min": _v(1, 2, 0), "max": _v(1, 5, 8)}


def test_version_range_wildcard_on_the_max_side_of_a_range():
  assert _spec.version_range("1.2.3..1.5.*") == {"min": _v(1, 2, 3), "max": _v(1, 5, MAX)}


def test_version_range_wildcard_on_both_sides_of_a_range():
  assert _spec.version_range("1.*..2.*") == {"min": _v(1, 0, 0), "max": _v(2, MAX, MAX)}


# --- version_range(): rejections ---

def test_version_range_rejects_garbage():
  with pytest.raises(ValueError, match="garbage"):
    _spec.version_range("garbage")


def test_version_range_rejects_min_greater_than_max():
  with pytest.raises(ValueError) as excinfo:
    _spec.version_range("2..1")
  message = str(excinfo.value)
  assert "2.0.0" in message and "1.0.0" in message


def test_version_range_rejects_a_dot_dot_b_dot_dot_c():
  with pytest.raises(ValueError, match=r"1\.\.2\.\.3"):
    _spec.version_range("1..2..3")


def test_version_range_rejects_empty_string():
  with pytest.raises(ValueError, match="blank"):
    _spec.version_range("")


def test_version_range_rejects_whitespace_only_string():
  with pytest.raises(ValueError, match="blank"):
    _spec.version_range("   ")


def test_version_range_rejects_more_than_three_components():
  with pytest.raises(ValueError, match=r"1\.2\.3\.4"):
    _spec.version_range("1.2.3.4")


def test_version_range_rejects_non_integer_component():
  with pytest.raises(ValueError, match=r"1\.a\.3"):
    _spec.version_range("1.a.3")


def test_version_range_rejects_component_above_the_32bit_bound():
  with pytest.raises(ValueError, match=str(MAX + 1)):
    _spec.version_range(str(MAX + 1))


def test_version_range_rejects_whitespace_inside_a_component():
  with pytest.raises(ValueError, match=r"1\. 2\.3"):
    _spec.version_range("1. 2.3")


# --- requirements(): field name mapping, None omission, scalar -> list widening ---

def test_requirements_all_fields_map_to_their_camel_case_wire_names():
  result = _spec.requirements(
    cpu_count=4, memory_mb=8192, disk_available_mb=20480,
    gpu=True, gpu_memory_mb=4096, sandbox_heap_mb=2048,
    platform="linux", arch=["x86_64", "aarch64"], gpu_name="NVIDIA A100",
    runtime_version="2.*", engine_version=["2.*"],
  )
  assert result == {
    "cpuCount": 4, "memoryMb": 8192, "diskAvailableMb": 20480,
    "gpu": True, "gpuMemoryMb": 4096, "sandboxHeapMb": 2048,
    "os": ["linux"], "arch": ["x86_64", "aarch64"], "gpuName": ["NVIDIA A100"],
    "runtimeVersion": "2.*", "engineVersion": ["2.*"],
  }


def test_requirements_with_nothing_set_omits_every_key():
  assert _spec.requirements() == {}


def test_requirements_scalar_strings_widen_to_single_element_lists():
  result = _spec.requirements(platform="linux", arch="x86_64", gpu_name="A100", engine_version="2.*")
  assert result["os"] == ["linux"]
  assert result["arch"] == ["x86_64"]
  assert result["gpuName"] == ["A100"]
  assert result["engineVersion"] == ["2.*"]


def test_requirements_gpu_false_is_sent_not_omitted():
  assert _spec.requirements(gpu=False) == {"gpu": False}


def test_requirements_rejects_a_malformed_runtime_version():
  with pytest.raises(ValueError, match="garbage"):
    _spec.requirements(runtime_version="garbage")


def test_requirements_rejects_a_malformed_engine_version_entry():
  with pytest.raises(ValueError, match="garbage"):
    _spec.requirements(engine_version=["1.2.3", "garbage"])


# --- dataset_fields(): config.json's datasets -> {dataset: {field: dtype}} ---

def test_dataset_fields_flattens_name_and_type():
  config = {"datasets": {"Iris": {"fields": [
    {"name": "sepal_length", "type": "float32"},
    {"name": "species", "type": "int64"},
  ]}}}
  assert _spec.dataset_fields(config) == {"Iris": {"sepal_length": "float32", "species": "int64"}}


def test_dataset_fields_preserves_shape_in_availability_policy():
  config = {"datasets": {"Extra": {"fields": [{"name": "weight", "type": "float32", "shape": [3]}]}}}
  assert _spec.dataset_fields(config) == {"Extra": {"weight": "float32[3]"}}
  assert _spec.data_availability_policies(_spec.dataset_fields(config))[0]["fields"] == {"weight": "float32[3]"}


def test_dataset_fields_covers_every_declared_dataset():
  config = {"datasets": {
    "Iris": {"fields": [{"name": "a", "type": "float32"}]},
    "Extra": {"fields": [{"name": "b", "type": "int64"}]},
  }}
  assert set(_spec.dataset_fields(config)) == {"Iris", "Extra"}


def test_dataset_fields_no_datasets_key_is_empty():
  assert _spec.dataset_fields({}) == {}


def test_dataset_fields_dataset_without_fields_key_is_an_empty_dict():
  assert _spec.dataset_fields({"datasets": {"Empty": {}}}) == {"Empty": {}}


# --- data_availability_policies(): inference default, overrides by name/alias, failures ---

def test_data_availability_policies_default_inference_has_min_count_one_and_no_slice():
  inferred = {"Iris": {"sepal_length": "float32"}}
  assert _spec.data_availability_policies(inferred) == [{
    "dataset": "Iris", "version": None, "minCount": 1,
    "fields": {"sepal_length": "float32"}, "slice": None,
  }]


def test_data_availability_policies_override_by_name():
  inferred = {"Iris": {"sepal_length": "float32"}}
  ref = FederatedDataset(name="Iris", min_count=10, slice=25, version="v3")
  assert _spec.data_availability_policies(inferred, [ref]) == [{
    "dataset": "Iris", "version": "v3", "minCount": 10,
    "fields": {"sepal_length": "float32"}, "slice": 25,
  }]


def test_data_availability_policies_override_by_alias_emits_the_refs_own_name():
  inferred = {"Extra": {"weight": "float32"}}
  ref = FederatedDataset(name="Weights", min_count=2, alias="Extra")
  assert _spec.data_availability_policies(inferred, [ref]) == [{
    "dataset": "Weights", "version": None, "minCount": 2,
    "fields": {"weight": "float32"}, "slice": None,
  }]


def test_data_availability_policies_unknown_dataset_name_lists_the_inferred_names():
  inferred = {"Iris": {}, "Extra": {}}
  with pytest.raises(ValueError) as excinfo:
    _spec.data_availability_policies(inferred, [FederatedDataset(name="Bogus")])
  message = str(excinfo.value)
  assert "Bogus" in message and "Iris" in message and "Extra" in message


def test_data_availability_policies_two_overrides_resolving_to_the_same_key_raise():
  inferred = {"Iris": {}}
  refs = [FederatedDataset(name="Iris", min_count=1), FederatedDataset(name="Iris", min_count=2)]
  with pytest.raises(ValueError, match="Iris"):
    _spec.data_availability_policies(inferred, refs)


# --- validate_datasets(): schema-independent rules (DriverService.kt:161-168) ---

def test_validate_datasets_accepts_min_count_zero():
  _spec.validate_datasets([FederatedDataset(name="Iris", min_count=0)])


def test_validate_datasets_none_is_a_noop():
  _spec.validate_datasets(None)


def test_validate_datasets_rejects_negative_min_count():
  with pytest.raises(ValueError, match="minCount"):
    _spec.validate_datasets([FederatedDataset(name="Iris", min_count=-1)])


def test_validate_datasets_rejects_zero_slice():
  with pytest.raises(ValueError, match="slice must be positive"):
    _spec.validate_datasets([FederatedDataset(name="Iris", min_count=0, slice=0)])


def test_validate_datasets_rejects_slice_below_min_count():
  with pytest.raises(ValueError, match="slice must be >= minCount"):
    _spec.validate_datasets([FederatedDataset(name="Iris", min_count=5, slice=3)])


def test_validate_datasets_accepts_slice_at_the_max_boundary():
  _spec.validate_datasets([FederatedDataset(name="Iris", min_count=1, slice=10_000_000)])


def test_validate_datasets_rejects_slice_one_above_the_max_boundary():
  with pytest.raises(ValueError, match="10000000"):
    _spec.validate_datasets([FederatedDataset(name="Iris", min_count=1, slice=10_000_001)])


# --- validate_slice(): the schema-dependent check (ported validateSlice) ---

def test_validate_slice_with_no_slice_is_a_noop():
  _spec.validate_slice(FederatedDataset(name="Iris"), {})


def test_validate_slice_passes_when_the_name_is_inferred():
  _spec.validate_slice(FederatedDataset(name="Iris", slice=10), {"Iris": {}})


def test_validate_slice_passes_when_the_alias_is_inferred():
  _spec.validate_slice(FederatedDataset(name="Weights", alias="Extra", slice=10), {"Extra": {}})


def test_validate_slice_rejects_a_dataset_absent_from_the_inferred_map():
  with pytest.raises(ValueError, match="Transformed"):
    _spec.validate_slice(FederatedDataset(name="Transformed", slice=10), {"Iris": {}})


# --- sanitize_project(): parity with TaskRunCmd.kt's sanitizeProject ---

def test_sanitize_project_leaves_a_valid_name_untouched():
  assert _spec.sanitize_project("IrisClassifier") == "IrisClassifier"


def test_sanitize_project_replaces_unsupported_characters_with_a_dot():
  assert _spec.sanitize_project("My Model!") == "My.Model."


def test_sanitize_project_strips_leading_dot_dash_and_underscore():
  assert _spec.sanitize_project("--..__Foo") == "Foo"


def test_sanitize_project_truncates_to_128_characters():
  assert _spec.sanitize_project("a" * 200) == "a" * 128


def test_sanitize_project_all_invalid_characters_falls_back_to_ifed():
  assert _spec.sanitize_project("///") == "ifed"


def test_sanitize_project_empty_string_falls_back_to_ifed():
  assert _spec.sanitize_project("") == "ifed"


# --- metrics_spec(): omitted backend, project default to the sanitized model name ---

def test_metrics_spec_is_none_when_backend_is_none():
  assert _spec.metrics_spec(None, "proj", "Model") is None


def test_metrics_spec_uses_the_given_project():
  assert _spec.metrics_spec("trackio", "myproject", "Model") == {
    "backend": "trackio", "project": "myproject",
  }


def test_metrics_spec_defaults_project_to_the_sanitized_model_class_name():
  result = _spec.metrics_spec("trackio", None, "My Model!")
  assert result == {"backend": "trackio", "project": _spec.sanitize_project("My Model!")}


# --- task(): the FederatedTask body assembly ---

_TASK_KWARGS = dict(
  population="/jetbrains/nightly", cardinality=2, version="*",
  runtime={"abi": "2.0.0", "python": "3.13", "torch": "2.14"},
  server_plan=_spec.EMPTY_REF, agent_plan=_spec.EMPTY_REF, source_state=_spec.EMPTY_REF,
  data_availability=[], assign_separation=None, require={}, iterations=2,
)


def _task(**overrides):
  return _spec.task(**{**_TASK_KWARGS, **overrides})


def test_task_work_dir_is_always_empty_string():
  assert _task()["computation"]["workDir"] == ""


def test_task_empty_ref_has_blank_path_and_checksum():
  assert _spec.EMPTY_REF == {"path": "", "checksum": ""}


def test_task_carries_the_given_artifact_refs():
  ref = {"path": "tasks/x/model.pt", "checksum": "abc123"}
  body = _task(server_plan=ref, agent_plan=ref, source_state=ref)
  assert body["computation"]["serverPlan"] == ref
  assert body["computation"]["agentPlan"] == ref
  assert body["computation"]["sourceState"] == ref


def test_task_iteration_count_is_top_level_not_nested_under_computation():
  body = _task(iterations=7)
  assert body["iterationCount"] == 7
  assert "iterationCount" not in body["computation"]


def test_task_metrics_key_is_absent_when_metrics_is_none():
  assert "metrics" not in _task(metrics=None)


def test_task_metrics_key_is_present_when_metrics_is_given():
  metrics = {"backend": "trackio", "project": "p"}
  assert _task(metrics=metrics)["metrics"] == metrics


def test_task_version_none_defaults_to_the_wildcard_range():
  assert _task(version=None)["population"]["version"] == _spec.version_range("*")


def test_task_assign_separation_none_defaults_to_zero_delta():
  assert _task(assign_separation=None)["computation"]["policy"]["assignSeparation"] == \
    {"iterationDelta": 0}


def test_task_assign_separation_uses_the_given_value():
  assert _task(assign_separation=2)["computation"]["policy"]["assignSeparation"] == \
    {"iterationDelta": 2}


# --- iteration_spec(): DriverService.validateIteration, client-side ---

def _iteration(**overrides) -> dict:
  fields = {"after": 0, "source_state": {"path": "tasks/x/state.pt", "checksum": "abc"}}
  fields.update(overrides)
  return _spec.iteration_spec(**fields)


def test_iteration_spec_carries_the_precondition_and_the_source():
  body = _iteration(after=4)
  assert body == {"afterIteration": 4,
                  "sourceState": {"path": "tasks/x/state.pt", "checksum": "abc"}}


def test_iteration_spec_omits_cardinality_when_not_given():
  assert "cardinality" not in _iteration()


def test_iteration_spec_keeps_a_given_cardinality():
  assert _iteration(cardinality=3)["cardinality"] == 3


def test_iteration_spec_rejects_a_negative_precondition():
  with pytest.raises(ValueError, match="afterIteration"):
    _iteration(after=-1)


@pytest.mark.parametrize("path", ["", "/abs/state.pt", "tasks/../state.pt"])
def test_iteration_spec_rejects_a_path_the_driver_refuses(path):
  with pytest.raises(ValueError, match="sourceState.path"):
    _iteration(source_state={"path": path, "checksum": "abc"})


def test_iteration_spec_rejects_an_empty_checksum():
  with pytest.raises(ValueError, match="checksum"):
    _iteration(source_state={"path": "tasks/x/state.pt", "checksum": ""})


@pytest.mark.parametrize("cardinality", [0, -1, _spec.MAX_ITERATION_CARDINALITY + 1])
def test_iteration_spec_rejects_a_cardinality_outside_the_driver_bounds(cardinality):
  with pytest.raises(ValueError, match="cardinality"):
    _iteration(cardinality=cardinality)


def test_iteration_spec_accepts_the_maximum_cardinality():
  assert _iteration(cardinality=_spec.MAX_ITERATION_CARDINALITY)["cardinality"] == 10_000


def test_task_source_state_may_be_none_for_a_client_driven_task():
  body = _task(source_state=None, iterations=0)
  assert body["computation"]["sourceState"] is None
  assert body["iterationCount"] == 0


def test_dataset_fields_preserves_scalar_and_multidimensional_shapes():
  config = {"datasets": {"Images": {"fields": [
    {"name": "image", "type": "float32", "shape": [3, 32, 32]},
    {"name": "label", "type": "categorical", "shape": []},
    {"name": "weight", "type": "float64", "shape": None},
  ]}}}
  assert _spec.dataset_fields(config) == {"Images": {
    "image": "float32[3,32,32]", "label": "categorical", "weight": "float64",
  }}
