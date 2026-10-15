# The verdict of ci-ok, the single required check. Input: toJSON(needs). --arg event: the event
# that triggered the run. Prints one line per job that did not pass; silence means the run is good.
#
# Anything but success is a failure, except test-huge, which runs only in the merge queue, and a
# job the change set cannot change the outcome of (affected.sh). Each job is pardoned by its own
# flag, never by one that governs a different job.
(.affected.outputs // {}) as $o
| { native: ($o.native_needed == "false"),
    build: ($o.build_needed == "false"),
    test: ($o.tests_needed == "false"),
    "test-sdk": ($o.sdk_needed == "false"),
    "test-huge": ($o.huge_needed == "false" or $o.huge_enabled == "false") } as $pardon
| to_entries[]
| select(.value.result != "success")
| select((.key == "test-huge" and $event != "merge_group" and .value.result == "skipped") | not)
| select((.value.result == "skipped" and $pardon[.key]) | not)
| .key + " (" + .value.result + ")"
