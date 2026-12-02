# Static analysis

The daemon, its command-line client and the MCP server are compiled with every
javac lint as an error. `--gate 43` runs SpotBugs with find-sec-bugs over the
extension (accepted findings: `baseline-java.txt`).

    ./build_test.sh --gate 43

## The baseline

One line per (tool, file, check):

    tool | file | check | count | the reason it is accepted

The count is how many findings of that kind are accepted, so a finding that
moves a line does not break the comparison, and one that appears or disappears
does. Every line needs its reason, read from the code at that place. "Too many
to look at" is not a reason.
