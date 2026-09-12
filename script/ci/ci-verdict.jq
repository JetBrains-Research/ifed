# The verdict of ci-ok, the single required check. Input: toJSON(needs). --arg event: the event
# that triggered the run. Prints one line per job that did not pass; silence means the run is good.
#
# Anything but success is a failure, except test-huge, which runs only in the merge queue.
to_entries[]
| select(.value.result != "success")
| select((.key == "test-huge" and $event != "merge_group" and .value.result == "skipped") | not)
| .key + " (" + .value.result + ")"
