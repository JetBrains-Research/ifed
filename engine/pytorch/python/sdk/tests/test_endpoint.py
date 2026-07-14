"""Endpoint normalization vectors (mirrored by the Kotlin EndpointIdentityTest)."""

import pytest

from ifed._endpoint import endpoints_conflict, normalize_endpoint

# (input, expected-normal-form)
VECTORS = [
  ("http://Example.COM/", "http://example.com"),
  ("http://example.com:80/", "http://example.com"),
  ("https://example.com:443", "https://example.com"),
  ("http://example.com:15004", "http://example.com:15004"),
  ("https://example.com:8443/", "https://example.com:8443"),
  ("http://example.com/base/", "http://example.com/base"),
  ("http://example.com/base/path", "http://example.com/base/path"),
  ("HTTP://Host:80/Base/", "http://host/Base"),  # scheme+host lowercased, path case kept
  ("http://user:pw@example.com:80/", "http://user:pw@example.com"),
  ("http://127.0.0.1:55004", "http://127.0.0.1:55004"),
]


@pytest.mark.parametrize("raw, expected", VECTORS)
def test_normalize(raw, expected):
  assert normalize_endpoint(raw) == expected


def test_localhost_and_loopback_ip_are_not_equated():
  assert endpoints_conflict("http://localhost:15004", "http://127.0.0.1:15004")


def test_same_target_variants_do_not_conflict():
  assert not endpoints_conflict("http://Example.com:80/", "http://example.com")
  assert not endpoints_conflict("https://h:443/base/", "https://h/base")


def test_conflicting_ports_conflict():
  assert endpoints_conflict("http://example.com:15004", "http://example.com:55004")


def test_rejects_relative_or_empty():
  with pytest.raises(ValueError):
    normalize_endpoint("")
  with pytest.raises(ValueError):
    normalize_endpoint("example.com/no-scheme")
