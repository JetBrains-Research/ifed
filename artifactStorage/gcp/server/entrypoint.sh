#!/usr/bin/env sh

/bin/fake-gcs-server -scheme http -port "$PORT" -external-url "http://localhost:$PORT"
