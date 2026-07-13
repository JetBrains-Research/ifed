#!/usr/bin/env python3
"""Unit test for the api-gate `./version` probe (version_probe.routers) — the route-table parse. Pure stdlib.
Run: `python3 api-gate/test_version_probe.py`."""
import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import version_probe as VP  # noqa: E402

_YAML = '''\
http:
  middlewares:
    auth:
      forwardAuth:
        maxResponseBodySize: 4096
  routers:
    a-route:
      rule: "PathPrefix(`/a/`)"
      service: alpha
      entryPoints: [ web ]
{{- if ne (env "X") "true" }}
      middlewares:
        - auth
{{- end }}
    b-route:
      rule: "Path(`/b:go`)"
      service: beta
      priority: 100
  services:
    alpha:
      loadBalancer:
        servers:
          - url: {{env "A_URL"}}
'''


class ApiGateRoutersTest(unittest.TestCase):
    def setUp(self):
        self.r = VP.routers(_YAML)

    def test_extracts_exactly_the_routers(self):
        self.assertEqual(set(self.r), {"a-route", "b-route"})

    def test_rule_and_service_joined(self):
        self.assertEqual(self.r["a-route"], "PathPrefix(`/a/`) -> alpha")
        self.assertEqual(self.r["b-route"], "Path(`/b:go`) -> beta")  # colon inside the rule survives

    def test_noise_excluded(self):
        for k in ("auth", "alpha", "middlewares"):  # middleware, backend service, list items are not routers
            self.assertNotIn(k, self.r)


if __name__ == "__main__":
    unittest.main(verbosity=2)
