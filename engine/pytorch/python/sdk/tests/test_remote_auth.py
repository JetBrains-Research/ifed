import json
import os
import stat
import urllib.error
from datetime import datetime, timedelta, timezone

import pytest

from ifed.remote import _auth


@pytest.fixture(autouse=True)
def home(monkeypatch, tmp_path):
  monkeypatch.setenv("HOME", str(tmp_path))
  return tmp_path


def _write_raw(text):
  path = _auth.credentials_path()
  os.makedirs(os.path.dirname(path), exist_ok=True)
  with open(path, "w", encoding="utf-8") as handle:
    handle.write(text)


def _credentials(**overrides):
  base = {
    "access_token": "ACCESS", "refresh_token": "REFRESH", "id_token": "ID",
    "expiry": "2099-01-01T00:00:00.000000Z",
  }
  base.update(overrides)
  return base


# --- credentials_path() / save() / load(): the cache shared with the Kotlin CLI ---

def test_credentials_path_is_under_home_dot_ifed():
  assert _auth.credentials_path() == os.path.join(os.path.expanduser("~"), ".ifed", "credentials.json")


def test_save_writes_exactly_the_four_snake_case_keys_the_cli_expects():
  _auth.save(_credentials())
  with open(_auth.credentials_path(), encoding="utf-8") as handle:
    on_disk = json.load(handle)
  assert set(on_disk) == {"access_token", "refresh_token", "id_token", "expiry"}


def test_save_sets_owner_only_file_permissions():
  _auth.save(_credentials())
  mode = stat.S_IMODE(os.stat(_auth.credentials_path()).st_mode)
  assert mode == stat.S_IRUSR | stat.S_IWUSR


def test_save_leaves_no_window_where_the_file_is_group_or_other_readable(monkeypatch):
  path = _auth.credentials_path()
  real_chmod = os.chmod

  def spy_chmod(target, mode, *args, **kwargs):
    if target == path:
      current = stat.S_IMODE(os.stat(target).st_mode)
      assert current & (stat.S_IRWXG | stat.S_IRWXO) == 0, "readable by others before chmod ran"
    return real_chmod(target, mode, *args, **kwargs)

  monkeypatch.setattr(_auth.os, "chmod", spy_chmod)
  _auth.save(_credentials())
  mode = stat.S_IMODE(os.stat(path).st_mode)
  assert mode == stat.S_IRUSR | stat.S_IWUSR


def test_save_through_a_symlinked_path_raises_instead_of_writing_through_it(tmp_path):
  target = tmp_path / "elsewhere.json"
  path = _auth.credentials_path()
  os.makedirs(os.path.dirname(path), exist_ok=True)
  os.symlink(str(target), path)
  with pytest.raises(OSError):
    _auth.save(_credentials())
  assert not target.exists()


def test_save_then_load_round_trips_the_same_values():
  original = _credentials()
  _auth.save(original)
  assert _auth.load() == original


def test_load_returns_none_when_no_file_exists():
  assert _auth.load() is None


# --- load(): a malformed cache is absent, not an error (mirrors the Kotlin CLI's catch-and-null) ---

def test_load_returns_none_for_non_json_content():
  _write_raw("not json at all {{{")
  assert _auth.load() is None


def test_load_returns_none_for_truncated_json():
  _write_raw('{"access_token": "a", "id_token": "i", "expi')
  assert _auth.load() is None


def test_load_returns_none_when_id_token_is_missing():
  _write_raw(json.dumps({"access_token": "a", "expiry": "2099-01-01T00:00:00.000000Z"}))
  assert _auth.load() is None


def test_load_returns_none_when_expiry_is_missing():
  _write_raw(json.dumps({"access_token": "a", "id_token": "i"}))
  assert _auth.load() is None


def test_load_returns_none_for_an_unparsable_expiry_string():
  _write_raw(json.dumps({"id_token": "i", "expiry": "not-a-date"}))
  assert _auth.load() is None


def test_load_returns_none_for_a_top_level_json_array():
  _write_raw("[]")
  assert _auth.load() is None


# --- parse_instant(): the ISO-8601 forms Jackson emits ---

def test_parse_instant_accepts_a_trailing_z():
  parsed = _auth.parse_instant("2024-01-15T12:30:00Z")
  assert parsed.year == 2024 and parsed.hour == 12 and parsed.tzinfo is not None


def test_parse_instant_accepts_a_numeric_offset():
  parsed = _auth.parse_instant("2024-01-15T12:30:00+02:00")
  assert parsed.utcoffset() == timedelta(hours=2)


def test_parse_instant_accepts_fractional_seconds():
  parsed = _auth.parse_instant("2024-01-15T12:30:00.123456Z")
  assert parsed.microsecond == 123456


def test_parse_instant_fractional_seconds_are_optional():
  parsed = _auth.parse_instant("2024-01-15T12:30:00Z")
  assert parsed.microsecond == 0


def test_parse_instant_rejects_an_unrecognized_format():
  with pytest.raises(ValueError, match="Unrecognized instant"):
    _auth.parse_instant("not-a-date")


# --- is_expired(): expired / about to expire / valid ---

def test_is_expired_true_when_expiry_is_in_the_past():
  past = datetime.now(timezone.utc) - timedelta(hours=1)
  assert _auth.is_expired({"expiry": _auth.format_instant(past)}) is True


def test_is_expired_false_when_expiry_is_moments_away():
  soon = datetime.now(timezone.utc) + timedelta(seconds=5)
  assert _auth.is_expired({"expiry": _auth.format_instant(soon)}) is False


def test_is_expired_false_when_expiry_is_far_in_the_future():
  later = datetime.now(timezone.utc) + timedelta(days=1)
  assert _auth.is_expired({"expiry": _auth.format_instant(later)}) is False


# --- device flow: polling behaviour against a stubbed token endpoint ---

def _device_started(**overrides):
  base = {
    "device_code": "dc", "user_code": "UC-1234", "interval": 1, "expires_in": 30,
    "verification_url": "https://example.test/verify",
  }
  base.update(overrides)
  return base


def test_device_flow_keeps_polling_on_authorization_pending(monkeypatch):
  calls = {"n": 0}

  def fake_post(url, form, raise_on_error=True, **kwargs):
    if url == _auth.DEVICE_CODE_URL:
      return _device_started()
    calls["n"] += 1
    if calls["n"] < 3:
      return {"error": "authorization_pending"}
    return {"access_token": "AT", "id_token": "IT", "refresh_token": "RT", "expires_in": 3600}

  monkeypatch.setattr(_auth, "_post", fake_post)
  monkeypatch.setattr(_auth.time, "sleep", lambda seconds: None)
  credentials = _auth._device_flow()
  assert calls["n"] == 3
  assert credentials["id_token"] == "IT"


def test_device_flow_slow_down_lengthens_the_poll_interval(monkeypatch):
  sleeps = []
  responses = iter([
    {"error": "slow_down"},
    {"access_token": "AT", "id_token": "IT", "expires_in": 3600},
  ])

  def fake_post(url, form, raise_on_error=True, **kwargs):
    if url == _auth.DEVICE_CODE_URL:
      return _device_started(interval=5, expires_in=60)
    return next(responses)

  monkeypatch.setattr(_auth, "_post", fake_post)
  monkeypatch.setattr(_auth.time, "sleep", lambda seconds: sleeps.append(seconds))
  credentials = _auth._device_flow()
  assert sleeps == [5.0, 10.0]
  assert credentials["id_token"] == "IT"


def test_device_flow_raises_on_any_other_token_error(monkeypatch):
  def fake_post(url, form, raise_on_error=True, **kwargs):
    if url == _auth.DEVICE_CODE_URL:
      return _device_started()
    return {"error": "access_denied", "error_description": "user declined"}

  monkeypatch.setattr(_auth, "_post", fake_post)
  monkeypatch.setattr(_auth.time, "sleep", lambda seconds: None)
  with pytest.raises(_auth.AuthError, match="access_denied"):
    _auth._device_flow()


def test_device_flow_gives_up_once_expires_in_elapses(monkeypatch):
  clock = {"t": 0.0}

  def fake_post(url, form, raise_on_error=True, **kwargs):
    if url == _auth.DEVICE_CODE_URL:
      return _device_started(interval=5, expires_in=10)
    return {"error": "authorization_pending"}

  monkeypatch.setattr(_auth, "_post", fake_post)
  monkeypatch.setattr(_auth.time, "monotonic", lambda: clock["t"])
  monkeypatch.setattr(_auth.time, "sleep", lambda seconds: clock.__setitem__("t", clock["t"] + seconds))
  with pytest.raises(_auth.AuthError, match="timed out"):
    _auth._device_flow()


# --- refresh(): carries forward tokens a refresh response omits ---

def test_refresh_carries_forward_the_id_token_and_refresh_token_the_response_omits(monkeypatch):
  def fake_post(url, form, raise_on_error=True, **kwargs):
    assert form["grant_type"] == "refresh_token"
    return {"access_token": "NEW_ACCESS", "expires_in": 3600}

  monkeypatch.setattr(_auth, "_post", fake_post)
  cached = _credentials(access_token="OLD_ACCESS", refresh_token="OLD_REFRESH", id_token="OLD_ID")
  refreshed = _auth._refresh(cached)
  assert refreshed["id_token"] == "OLD_ID"
  assert refreshed["refresh_token"] == "OLD_REFRESH"
  assert refreshed["access_token"] == "NEW_ACCESS"


def test_refresh_raises_when_no_id_token_is_available_anywhere(monkeypatch):
  monkeypatch.setattr(_auth, "_post", lambda url, form, raise_on_error=True, **kwargs: {"access_token": "NEW"})
  cached = _credentials(id_token=None)
  with pytest.raises(_auth.AuthError, match="id_token"):
    _auth._refresh(cached)


# --- bearer(): the lazy ladder cache -> refresh -> device flow, and the AuthRejected/network split ---

def _future_credentials(**overrides):
  base = _credentials()
  base["expiry"] = _auth.format_instant(datetime.now(timezone.utc) + timedelta(hours=1))
  base.update(overrides)
  return base


def _past_credentials(**overrides):
  base = _credentials()
  base["expiry"] = _auth.format_instant(datetime.now(timezone.utc) - timedelta(hours=1))
  base.update(overrides)
  return base


def test_bearer_uses_the_cached_valid_id_token_without_any_network_call(monkeypatch):
  _auth.save(_future_credentials())
  monkeypatch.setattr(_auth, "_refresh", lambda cached, **kwargs: pytest.fail("must not refresh a valid token"))
  monkeypatch.setattr(_auth, "_device_flow", lambda **kwargs: pytest.fail("must not run the device flow"))
  assert _auth.bearer() == "ID"


def test_bearer_refreshes_an_expired_token_using_the_refresh_token(monkeypatch):
  _auth.save(_past_credentials())
  monkeypatch.setattr(_auth, "_refresh", lambda cached, **kwargs: _future_credentials(id_token="REFRESHED_ID"))
  assert _auth.bearer() == "REFRESHED_ID"


def test_bearer_propagates_a_network_fault_during_refresh(monkeypatch):
  _auth.save(_past_credentials())

  def fake_refresh(cached, **kwargs):
    raise urllib.error.URLError("connection refused")

  monkeypatch.setattr(_auth, "_refresh", fake_refresh)
  with pytest.raises(urllib.error.URLError):
    _auth.bearer()


def test_bearer_falls_through_to_the_device_flow_on_an_oauth_rejection(monkeypatch):
  _auth.save(_past_credentials())
  device_flow_called = []

  def fake_refresh(cached, **kwargs):
    raise _auth.AuthRejected("invalid_grant - Token has been expired or revoked")

  def fake_device_flow(**kwargs):
    device_flow_called.append(True)
    return _future_credentials(id_token="FRESH_ID")

  monkeypatch.setattr(_auth, "_refresh", fake_refresh)
  monkeypatch.setattr(_auth, "_device_flow", fake_device_flow)
  assert _auth.bearer() == "FRESH_ID"
  assert device_flow_called == [True]


def test_bearer_runs_the_device_flow_when_no_credentials_are_cached(monkeypatch):
  monkeypatch.setattr(_auth, "_device_flow", lambda **kwargs: _future_credentials(id_token="FIRST_LOGIN_ID"))
  assert _auth.bearer() == "FIRST_LOGIN_ID"


def test_force_bearer_always_runs_the_device_flow_even_with_a_valid_cache(monkeypatch):
  _auth.save(_future_credentials())
  monkeypatch.setattr(_auth, "_device_flow", lambda **kwargs: _future_credentials(id_token="FORCED_ID"))
  assert _auth.force_bearer() == "FORCED_ID"
