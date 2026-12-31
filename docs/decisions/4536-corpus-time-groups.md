# 4536: Corpus time groups

**Decision [DESIGN].** The corpus runner groups cases by measured median time into small (to 5 min), medium (to 30 min) and long; each group is a mason suite.

- Borders move with 20% slack (up above 6 and 36 min, down below 4 and 24 min), so a case does not flap.
- Under 3 passes the time guess decides.
- Times are read for this run's machine key (`runner` under MASON, else `local`); a case takes its slowest engine.
- One long case runs per night, by epoch day modulo the sorted case IDs.
- `corpus run --require-pass` (always set by `corpusTest`) exits 1 when nothing passed, so a machine without a corpus is red.
- Why: mason filters only with a `dev_command`; its time recording was not verified here. Grouping in the runner needs no mason change.
- Revisit when mason can filter and record suite times, or when the real timings show other borders fit better.
