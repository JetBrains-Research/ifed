import io
import hashlib
import json
import os
import stat
import urllib.error
from datetime import datetime, timedelta, timezone

import pytest

from ifed.remote import _auth

SERVER = "https://server.example"


def _save(credentials):
  return _auth.save(credentials, SERVER)


@pytest.fixture(autouse=True)
def home(monkeypatch, tmp_path):
  monkeypatch.setenv("HOME", str(tmp_path))
  return tmp_path


def _write_raw(text):
  path = _auth.credentials_path(SERVER)
  os.makedirs(os.path.dirname(path), exist_ok=True)
  with open(path, "w", encoding="utf-8") as handle:
    handle.write(text)


def _credentials(**overrides):
  base = {
    "client_id": "CLIENT", "client_secret": "CLIENT_SECRET",
    "access_token": "ACCESS", "refresh_token": "REFRESH", "id_token": "ID",
    "expiry": "2099-01-01T00:00:00.000000Z",
  }
  base.update(overrides)
  return base


# --- credentials_path() / save() / load(): the cache shared with the Kotlin CLI ---

def test_credentials_path_is_under_home_dot_ifed():
  assert _auth.credentials_path(SERVER).startswith(os.path.join(os.path.expanduser("~"), ".ifed", "credentials"))


def test_server_credentials_are_isolated_from_other_servers():
  first = "https://one.example"
  second = "https://two.example"
  digest = hashlib.sha256(first.encode("utf-8")).hexdigest()
  assert _auth.credentials_path(first).endswith("/credentials/" + digest + ".json")
  _auth.save(_credentials(), first)
  assert _auth.load(first) == _credentials()
  assert _auth.load(second) is None


def test_save_writes_the_shared_cli_credential_format():
  _save(_credentials())
  with open(_auth.credentials_path(SERVER), encoding="utf-8") as handle:
    on_disk = json.load(handle)
  assert set(on_disk) == {"client_id", "client_secret", "access_token", "refresh_token", "id_token", "expiry"}


def test_save_sets_owner_only_file_permissions():
  _save(_credentials())
  mode = stat.S_IMODE(os.stat(_auth.credentials_path(SERVER)).st_mode)
  assert mode == stat.S_IRUSR | stat.S_IWUSR


def test_save_leaves_no_window_where_the_file_is_group_or_other_readable(monkeypatch):
  path = _auth.credentials_path(SERVER)
  real_chmod = os.chmod

  def spy_chmod(target, mode, *args, **kwargs):
    if target == path:
      current = stat.S_IMODE(os.stat(target).st_mode)
      assert current & (stat.S_IRWXG | stat.S_IRWXO) == 0, "readable by others before chmod ran"
    return real_chmod(target, mode, *args, **kwargs)

  monkeypatch.setattr(_auth.os, "chmod", spy_chmod)
  _save(_credentials())
  mode = stat.S_IMODE(os.stat(path).st_mode)
  assert mode == stat.S_IRUSR | stat.S_IWUSR


def test_save_through_a_symlinked_path_raises_instead_of_writing_through_it(tmp_path):
  target = tmp_path / "elsewhere.json"
  path = _auth.credentials_path(SERVER)
  os.makedirs(os.path.dirname(path), exist_ok=True)
  os.symlink(str(target), path)
  with pytest.raises(OSError):
    _save(_credentials())
  assert not target.exists()


def test_save_then_load_round_trips_the_same_values():
  original = _credentials()
  _save(original)
  assert _auth.load(SERVER) == original


def test_load_returns_none_when_no_file_exists():
  assert _auth.load(SERVER) is None


# --- load(): a malformed cache is absent, not an error (mirrors the Kotlin CLI's catch-and-null) ---

def test_load_returns_none_for_non_json_content():
  _write_raw("not json at all {{{")
  assert _auth.load(SERVER) is None


def test_load_returns_none_for_truncated_json():
  _write_raw('{"access_token": "a", "id_token": "i", "expi')
  assert _auth.load(SERVER) is None


def test_load_returns_none_when_id_token_is_missing():
  _write_raw(json.dumps(_credentials(id_token=None)))
  assert _auth.load(SERVER) is None


def test_load_returns_none_when_expiry_is_missing():
  _write_raw(json.dumps(_credentials(expiry=None)))
  assert _auth.load(SERVER) is None


def test_load_returns_none_for_an_unparsable_expiry_string():
  _write_raw(json.dumps(_credentials(expiry="not-a-date")))
  assert _auth.load(SERVER) is None


def test_load_returns_none_for_a_top_level_json_array():
  _write_raw("[]")
  assert _auth.load(SERVER) is None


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


# --- refresh(): requires a fresh ID token and retains the refresh token ---

def test_refresh_retains_refresh_token_when_response_omits_it(monkeypatch):
  def fake_post(url, form, raise_on_error=True, **kwargs):
    assert form == {"client_id": "CLIENT", "client_secret": "CLIENT_SECRET",
                    "refresh_token": "OLD_REFRESH", "grant_type": "refresh_token"}
    return {"access_token": "NEW_ACCESS", "id_token": "NEW_ID", "expires_in": 3600}

  monkeypatch.setattr(_auth, "_post", fake_post)
  cached = _credentials(access_token="OLD_ACCESS", refresh_token="OLD_REFRESH", id_token="OLD_ID")
  refreshed = _auth._refresh(cached)
  assert refreshed["id_token"] == "NEW_ID"
  assert refreshed["refresh_token"] == "OLD_REFRESH"
  assert refreshed["access_token"] == "NEW_ACCESS"
  _save(refreshed)
  saved = _auth.load(SERVER)
  assert saved["client_id"] == "CLIENT"
  assert saved["client_secret"] == "CLIENT_SECRET"


def test_refresh_rejects_response_without_fresh_id_token(monkeypatch):
  monkeypatch.setattr(_auth, "_post", lambda url, form, raise_on_error=True, **kwargs: {"access_token": "NEW"})
  cached = _credentials()
  with pytest.raises(_auth.AuthError, match="id_token"):
    _auth._refresh(cached)


# --- bearer(): explicit token, cache, and refresh ---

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
  _save(_future_credentials())
  monkeypatch.setattr(_auth, "_refresh", lambda cached, **kwargs: pytest.fail("must not refresh a valid token"))
  assert _auth.bearer(server=SERVER) == "ID"


def test_bearer_refreshes_an_expired_token_using_the_refresh_token(monkeypatch):
  _save(_past_credentials())
  monkeypatch.setattr(_auth, "_refresh", lambda cached, **kwargs: _future_credentials(id_token="REFRESHED_ID"))
  assert _auth.bearer(server=SERVER) == "REFRESHED_ID"


def test_bearer_propagates_a_network_fault_during_refresh(monkeypatch):
  _save(_past_credentials())

  def fake_refresh(cached, **kwargs):
    raise urllib.error.URLError("connection refused")

  monkeypatch.setattr(_auth, "_refresh", fake_refresh)
  with pytest.raises(urllib.error.URLError):
    _auth.bearer(server=SERVER)


def test_bearer_reports_rejected_refresh_without_replacing_cache(monkeypatch):
  cached = _past_credentials()
  _save(cached)

  def fake_refresh(cached, **kwargs):
    raise _auth.AuthRejected("secret server response")

  monkeypatch.setattr(_auth, "_refresh", fake_refresh)
  with pytest.raises(_auth.AuthError, match="cached refresh token was rejected") as caught:
    _auth.bearer(server=SERVER)
  assert "secret server response" not in str(caught.value)
  assert _auth.load(SERVER) == cached


def test_missing_credentials_fail_with_setup_instructions_without_network(monkeypatch, capsys):
  monkeypatch.setattr(_auth, "_post", lambda *args, **kwargs: pytest.fail("must not contact OAuth"))
  with pytest.raises(_auth.AuthError) as caught:
    _auth.bearer(server=SERVER)
  message = str(caught.value)
  for instruction in ("ifed login --server <URL>", "CLI credential cache"):
    assert instruction in message
  assert caught.value.status == 401
  assert capsys.readouterr() == ("", "")


@pytest.mark.parametrize("field", ["client_id", "client_secret"])
@pytest.mark.parametrize("value", [None, "", "  ", 123])
def test_invalid_client_metadata_requires_login_without_refresh(monkeypatch, field, value):
  cached = _future_credentials()
  cached[field] = value
  _write_raw(json.dumps(cached))
  monkeypatch.setattr(_auth, "_post", lambda *args, **kwargs: pytest.fail("must not refresh invalid credentials"))
  with pytest.raises(_auth.AuthError, match="ifed login"):
    _auth.bearer(server=SERVER)


def test_old_credentials_require_login():
  cached = _future_credentials()
  del cached["client_id"]
  del cached["client_secret"]
  _write_raw(json.dumps(cached))
  with pytest.raises(_auth.AuthError, match="ifed login"):
    _auth.bearer(server=SERVER)


def test_rejected_cached_token_is_refreshed_before_recorded_expiry(monkeypatch):
  _save(_future_credentials())
  monkeypatch.setattr(_auth, "_refresh", lambda cached, **kwargs: _future_credentials(id_token="NEW"))
  assert _auth.bearer(server=SERVER, rejected="ID") == "NEW"
  assert _auth.load(SERVER)["id_token"] == "NEW"


def test_refresh_cannot_reuse_rejected_token(monkeypatch):
  _save(_future_credentials())
  monkeypatch.setattr(_auth, "_refresh", lambda cached, **kwargs: _future_credentials())
  with pytest.raises(_auth.AuthError, match="did not replace"):
    _auth.bearer(server=SERVER, rejected="ID")


def test_expired_cache_without_refresh_fails():
  _save(_past_credentials(refresh_token=None))
  with pytest.raises(_auth.AuthError, match="No usable credentials"):
    _auth.bearer(server=SERVER)


@pytest.mark.parametrize("status", [400, 401, 500])
def test_refresh_http_failure_does_not_expose_response_body(monkeypatch, status):
  def fail(*args, **kwargs):
    raise urllib.error.HTTPError("https://example.test", status, "error", {},
                                 io.BytesIO(b'{"error":"SECRET"}'))

  monkeypatch.setattr(_auth.urllib.request, "urlopen", fail)
  with pytest.raises(_auth.AuthError) as caught:
    _auth._refresh(_credentials())
  assert "SECRET" not in str(caught.value)
  assert "ifed login" in str(caught.value)
  assert isinstance(caught.value, _auth.AuthRejected) == (status in (400, 401))
