# The verdict of ci-ok, the single required check. Input: toJSON(needs). --arg fork: whether the
# head is a fork. Prints one line per job that did not pass; silence means the run is good.
#
# Anything but success is a failure, except test-huge, which a fork cannot authenticate to run.
to_entries[]
| select(.value.result != "success")
| select((.key == "test-huge" and $fork == "true" and .value.result == "skipped") | not)
| .key + " (" + .value.result + ")"
