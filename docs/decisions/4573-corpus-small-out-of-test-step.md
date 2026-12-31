# 4573: corpus-small is out of the test step

Decision: an empty corpus must not make the ordinary test red. `corpus-small` is registered in no step until the local corpus has small cases; then add it back to `[step.test]` and the `"**"` impact line.

Not chosen: having MASON treat a lone skipped result as not-run. That lives outside this repository.
