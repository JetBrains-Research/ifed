import argparse
import io
import re
import socket
import ssl
import sys
import urllib.error

import pytest

from ifed import cli
from ifed._failures import AgentExecutionError
from ifed.errors import DriverError, TaskFailed
from ifed.remote import _http
from ifed.remote._auth import AuthError


@pytest.fixture(autouse=True)
def clean_environment(monkeypatch):
  for name in ('IFED_SERVER', 'IFED_POPULATION', 'FORCE_COLOR', 'NO_COLOR'):
    monkeypatch.delenv(name, raising=False)


def failing(error):
  def main(args):
    raise error
  return main


@pytest.mark.parametrize('debug', [False, True])
def test_debug_is_cli_only(debug):
  args = cli.parse_args(argv=['--debug'] if debug else [])
  assert args.ifed.debug is debug
  for group in (args.ifed.datastore, args.ifed.submit, args.ifed.session):
    assert 'debug' not in group


@pytest.mark.parametrize('flag,kwargs', [('--debug', {}), ('--verbose', {'dest': 'debug'})])
def test_debug_cannot_be_shadowed(flag, kwargs):
  parser = argparse.ArgumentParser()
  parser.add_argument(flag, **kwargs)
  with pytest.raises(ValueError, match='reserved'):
    cli.parse_args(parser, [])


@pytest.mark.parametrize('result,expected', [(None, 0), (0, 0), (7, 7)])
def test_run_passes_arguments_and_returns_callback_status(result, expected):
  parser = argparse.ArgumentParser()
  parser.add_argument('--name')
  def main(args):
    assert args.name == 'iris'
    return result
  assert cli.run(main, parser=parser, argv=['--name', 'iris']) == expected


@pytest.mark.parametrize('cause,description', [
  (ConnectionRefusedError(), 'Server is inaccessible'),
  (ConnectionResetError(), 'Server is inaccessible'),
  (TimeoutError(), 'Server is inaccessible'),
  (socket.gaierror(), 'Server is inaccessible'),
  (ssl.SSLError(), 'TLS connection failed'),
])
@pytest.mark.parametrize('wrapped', [False, True])
def test_network_failures_name_actual_server_without_secrets(cause, description, wrapped, capsys):
  error = DriverError('private raw request', url='https://user:password@[::1]:999/private?sig=SECRET#fragment')
  error.__cause__ = urllib.error.URLError(cause) if wrapped else cause
  assert cli.run(failing(error), argv=['--server', 'https://driver.test']) == 1
  captured = capsys.readouterr()
  assert captured.out == ''
  assert captured.err == f'Error: {description}: https://[::1]:999\n'


@pytest.mark.parametrize('status,message', [(401, 'Authentication failed'), (403, 'Access denied'),
                                           (400, 'Server request failed'), (503, 'Server request failed')])
def test_http_failures_omit_response_body(status, message, capsys):
  error = DriverError('SECRET', status, 'SECRET')
  assert cli.run(failing(error), argv=['--server', 'https://ifed.example.org']) == 1
  output = capsys.readouterr().err
  assert message in output and 'https://ifed.example.org' in output
  assert 'SECRET' not in output and 'Traceback' not in output
  assert (f'HTTP {status}' in output) == (status not in (401, 403))


@pytest.mark.parametrize('error,message,status', [
  (AuthError('SECRET'), 'Authentication failed', 1),
  (TaskFailed('SECRET'), 'Task failed', 1),
  (TimeoutError('SECRET'), 'The operation timed out', 1),
  (RuntimeError('SECRET'), 'Unexpected error (RuntimeError)', 1),
  (KeyboardInterrupt(), 'Interrupted', 130),
  (AgentExecutionError('SOURCE_ROW_COUNT_MISMATCH', 'SOURCE_PREPARATION'), 'Source outputs have inconsistent row counts.', 1),
])
def test_failure_styles_and_exit_codes(error, message, status, capsys):
  assert cli.run(failing(error), argv=[]) == status
  output = capsys.readouterr().err
  assert output.startswith('Error: ') and message in output
  assert 'SECRET' not in output and 'Traceback' not in output


def test_validation_message_is_concise(capsys):
  assert cli.run(failing(ValueError('invalid batch size\nlong details')), argv=[]) == 1
  assert capsys.readouterr().err == 'Error: invalid batch size Use --debug for details.\n'


@pytest.mark.parametrize('error', [DriverError('request failed'), KeyboardInterrupt()])
def test_debug_preserves_exception_and_chain(error, capsys):
  cause = ConnectionRefusedError('original cause')
  error.__cause__ = cause
  with pytest.raises(type(error)) as raised:
    cli.run(failing(error), argv=['--debug'])
  assert raised.value is error and raised.value.__cause__ is cause
  assert 'Error: ' in capsys.readouterr().err


def test_caught_errors_can_print_their_traceback(capsys):
  try:
    raise ValueError('detailed failure') from RuntimeError('original cause')
  except ValueError as error:
    cli.print_error(error, debug=True)
  output = capsys.readouterr().err
  assert output.startswith('Error: detailed failure')
  assert 'Traceback' in output and 'original cause' in output


def test_red_terminal_errors_and_plain_redirects(monkeypatch):
  class Terminal(io.StringIO):
    def isatty(self):
      return True
  monkeypatch.setenv('TERM', 'xterm-256color')
  for stream, color in [(Terminal(), True), (io.StringIO(), False)]:
    monkeypatch.setattr(sys, 'stderr', stream)
    cli.print_error('[literal text]')
    assert ('\x1b[31m' in stream.getvalue()) is color
    assert ('\x1b[1;31mError' in stream.getvalue()) is color
    assert 'Error: [literal text]' in re.sub(r'\x1b\[[0-9;]*m', '', stream.getvalue())


@pytest.mark.parametrize('argv', [['--unknown'], ['--iterations', '0'], ['--cardinality', 'bad']])
def test_argument_errors_share_styling(argv, capsys):
  with pytest.raises(SystemExit) as error:
    cli.run(lambda args: pytest.fail('must not execute'), argv=argv)
  assert error.value.code == 2
  output = capsys.readouterr()
  assert 'Error: ' in output.err and 'Traceback' not in output.err and not output.out


def test_help_is_successful_and_lists_debug(capsys):
  with pytest.raises(SystemExit) as error:
    cli.run(lambda args: pytest.fail('must not execute'), argv=['--help'])
  assert error.value.code == 0
  output = capsys.readouterr()
  assert '--debug' in output.out and not output.err


@pytest.mark.parametrize('custom_handler', [False, True])
def test_runner_restores_parser_and_global_hook(custom_handler):
  parser = argparse.ArgumentParser()
  if custom_handler:
    parser.error = lambda message: None
  previous = parser.error
  hook = sys.excepthook
  assert cli.run(failing(RuntimeError()), parser=parser, argv=[]) == 1
  assert parser.error == previous and sys.excepthook is hook
  assert ('error' in parser.__dict__) is custom_handler


def test_explicit_exit_is_preserved():
  with pytest.raises(SystemExit) as error:
    cli.run(failing(SystemExit(9)), argv=[])
  assert error.value.code == 9


def test_task_recovery_metadata_remains_visible(capsys):
  error = DriverError('SECRET')
  error.task_id = 'task-123'
  cli.run(failing(error), argv=[])
  assert 'Use --attach-to task-123 to resume.' in capsys.readouterr().err


def test_direct_http_calls_still_raise_with_retry_cause_and_endpoint(monkeypatch, capsys):
  cause = urllib.error.URLError(ConnectionRefusedError())
  attempts = []
  def unavailable(*args, **kwargs):
    attempts.append(1)
    raise cause
  monkeypatch.setattr(_http._OPENER, 'open', unavailable)
  monkeypatch.setattr(_http, '_backoff', lambda *args, **kwargs: None)
  with pytest.raises(DriverError) as raised:
    _http.Driver('http://driver.test').status('task-1')
  assert raised.value.url == 'http://driver.test/driver/v1/tasks/task-1'
  assert raised.value.__cause__ is cause
  assert len(attempts) == _http.MAX_ATTEMPTS
  assert not capsys.readouterr().err


@pytest.mark.parametrize('operation', ['upload', 'download'])
def test_artifact_failures_name_artifact_server(operation, monkeypatch, tmp_path, capsys):
  def unavailable(*args, **kwargs):
    raise urllib.error.URLError(ConnectionRefusedError())
  monkeypatch.setattr(_http._OPENER, 'open', unavailable)
  monkeypatch.setattr(_http, '_backoff', lambda *args, **kwargs: None)
  path = tmp_path / 'artifact'
  path.write_bytes(b'data')
  storage = {'type': 'Http', 'endpoint': 'https://artifacts.test'}
  def main(args):
    if operation == 'upload':
      _http.upload(storage, str(path), 'objects/private?sig=SECRET')
    else:
      _http.download(storage, {'path': 'objects/private?sig=SECRET', 'checksum': ''}, str(path))
  assert cli.run(main, argv=['--server', 'https://driver.test']) == 1
  assert capsys.readouterr().err == 'Error: Server is inaccessible: https://artifacts.test\n'
