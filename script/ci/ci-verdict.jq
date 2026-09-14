# The verdict of ci-ok, the single required check. Input: toJSON(needs). --arg event: the event
# that triggered the run. Prints one line per job that did not pass; silence means the run is good.
#
# Anything but success is a failure, except test-huge, which runs only in the merge queue, and
# the tiers themselves when the change set cannot change a test outcome (affected.sh).
(.affected.outputs.tests_needed == "false") as $untested
| to_entries[]
| select(.value.result != "success")
| select((.key == "test-huge" and $event != "merge_group" and .value.result == "skipped") | not)
| select(($untested
          and .value.result == "skipped"
          and (.key | IN("build", "test", "test-huge"))) | not)
| .key + " (" + .value.result + ")"
