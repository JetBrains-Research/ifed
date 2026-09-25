import pytest
import torch

from ifed.metrics import weighted_fedavg


@pytest.fixture(params=["cpu", "mps", "cuda"])
def device(request):
  if request.param == "mps" and not torch.backends.mps.is_available():
    pytest.skip("MPS unavailable")
  if request.param == "cuda" and not torch.cuda.is_available():
    pytest.skip("CUDA unavailable")
  return request.param


@pytest.mark.parametrize("dtype", [
  torch.float16, torch.bfloat16, torch.float32, torch.float64,
  torch.complex64, torch.complex128, torch.int8, torch.int32, torch.int64, torch.bool,
])
@pytest.mark.parametrize("layout", ["scalar", "matrix", "transposed", "expanded", "empty"])
def test_average_matches_high_precision_reference(device, dtype, layout):
  if device == "mps" and dtype in (torch.float64, torch.complex64, torch.complex128):
    pytest.skip("MPS does not support this dtype")
  generator = torch.Generator().manual_seed(42)
  tensors = []
  for _ in range(8):
    if dtype == torch.bool:
      value = torch.randint(2, (4, 3), generator=generator).bool()
    elif not dtype.is_floating_point and not dtype.is_complex:
      value = torch.randint(-10, 11, (4, 3), generator=generator).to(dtype)
    else:
      value = torch.randn(4, 3, generator=generator, dtype=dtype)
    if layout == "scalar":
      value = value[0, 0]
    elif layout == "transposed":
      value = value.T
    elif layout == "expanded":
      value = value[:1].expand(4, 3)
    elif layout == "empty":
      value = value[:0]
    tensors.append(value.to(device))
  weights = [float(i + 1) for i in range(len(tensors))]
  originals = [value.cpu().clone() for value in tensors]
  result = weighted_fedavg([{"w": value} for value in tensors], weights)["w"]
  reference_dtype = torch.complex128 if dtype.is_complex else torch.float64
  expected = sum(value.to(reference_dtype) * weight for value, weight in zip(originals, weights)) / sum(weights)
  expected_dtype = dtype if dtype.is_floating_point or dtype.is_complex else torch.get_default_dtype()
  assert result.dtype == expected_dtype
  assert result.device.type == device
  if dtype in (torch.float16, torch.bfloat16):
    previous = sum(value * (weight / sum(weights)) for value, weight in zip(tensors, weights))
    torch.testing.assert_close(result, previous, rtol=0, atol=0)
    # Bound sequential multiply/add rounding against a float64 reference.
    epsilon = torch.finfo(dtype).eps
    scale = sum(value.double().abs() * weight for value, weight in zip(originals, weights)) / sum(weights)
    bound = len(tensors) * epsilon / (1 - len(tensors) * epsilon) * scale
    assert bool(((result.cpu().double() - expected).abs() <= bound).all())
  else:
    torch.testing.assert_close(result.cpu(), expected.to(expected_dtype))
  for actual, original in zip(tensors, originals):
    torch.testing.assert_close(actual.cpu(), original, rtol=0, atol=0)


@pytest.mark.parametrize("agents", [1, 3])
def test_outputs_are_independent_of_agents_and_other_parameters(device, agents):
  shared = torch.arange(8, dtype=torch.float32, device=device)
  params = {"z": shared.reshape(2, 4), "a": shared}
  result = weighted_fedavg([params] * agents, [1.] * agents)
  assert list(result) == ["a", "z"]
  result["a"].zero_()
  torch.testing.assert_close(shared, torch.arange(8, dtype=torch.float32, device=device))
  torch.testing.assert_close(result["z"].flatten(), shared)
  result["z"].add_(10)
  torch.testing.assert_close(shared, torch.arange(8, dtype=torch.float32, device=device))


def test_averaging_preserves_gradients():
  tensors = [torch.tensor([1., 3.], dtype=torch.float64, requires_grad=True),
             torch.tensor([5., -1.], dtype=torch.float64, requires_grad=True)]
  result = weighted_fedavg([{"w": value} for value in tensors], [1., 3.])["w"]
  gradients = torch.autograd.grad(result.square().sum(), tensors)
  torch.testing.assert_close(result, torch.tensor([4., 0.], dtype=torch.float64))
  torch.testing.assert_close(gradients[0], torch.tensor([2., 0.], dtype=torch.float64))
  torch.testing.assert_close(gradients[1], torch.tensor([6., 0.], dtype=torch.float64))


@pytest.mark.parametrize("dtype", [torch.float16, torch.bfloat16, torch.float32, torch.float64])
def test_large_values_remain_finite_when_averaged(dtype):
  value = torch.full((4,), torch.finfo(dtype).max, dtype=dtype)
  result = weighted_fedavg([{"w": value}] * 4, [1.] * 4)["w"]
  torch.testing.assert_close(result, value)
  assert bool(torch.isfinite(result).all())
