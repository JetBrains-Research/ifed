#!/bin/sh

/etc/temporal/entrypoint.sh autosetup 2>&1 | grep -v "INFO" | grep -v "DEBUG"