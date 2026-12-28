# Lean proofs

Lean 4 proofs that some of the proxy's and agent's functions do what their KDocs say for every input. The TLA+ specs
beside them, in `specs/tla`, model-check the proxy's and agent's concurrency in small configurations; these prove
functions that hold no lock, or that run under one, for all inputs.

`make lean-checks` (from the repo root) builds the proofs, and fails if any of them doesn't check, if a proof is left as
`sorry` (the lakefile makes a warning an error), or if `Proofs.lean`, which imports them all, finds a Lean file here it
doesn't import, a declaration that rests on an axiom beyond Lean's standard three, or a theorem named in bold below that
its proof doesn't have. It needs [elan](https://github.com/leanprover/elan), which installs the toolchain
`lean-toolchain` pins the first time it runs. The proofs use core Lean alone, with no Mathlib, and build in under a
minute once the toolchain is installed.
`make all-tests` runs them, and so does `make release`, whose `release-check` fails first when elan isn't installed; CI
doesn't.

## What's Proven

### `GlobMatch`: the auth path glob matcher

`AgentAuthManager.globMatches` matches an auth identity's path globs (`proxy.auth`'s `paths`).

- **`globMatches_iff`**: the model returns true exactly when the glob matches the text by the rules in
  `GlobMatch/Spec.lean`: `*` matches any run of characters, the empty run included, `?` matches any one, and every other
  character matches itself. `AgentAuthManagerTest` compares the Kotlin with the regex it replaced on 20,000 random globs
  of up to 6 characters and paths of up to 8; the proof covers every length.
- **`run_finishes`**: the loop's body runs at most (|text| + 1)·(|glob| + 1) times, so for a given glob the work grows
  linearly with the path. The regex the matcher replaced backtracked through every placement of every star and took
  about 9 seconds for `*_*_*_*_metrics` on a 512-character path (October #22).

The model reads text as UTF-16 code units, as Kotlin indexes a `String`. It and the proof take the alphabet and its `*`
and `?` as parameters (**`globMatchesOver_iff`**), since neither looks at a character beyond asking whether it's one of
the two.

The proof follows the argument in the function's KDoc. Once the loop passes a `*`, nothing before it needs another
look: the glob matches the text exactly when the glob from its last `*` matches the text from where that star's run
ends (`starEnd`), and the characters between the star and `g` have matched the text's between `starEnd` and `t` one for
one (`Inv` in `GlobMatch/Proof.lean`). For the step count, `starEnd` never falls and each backtrack raises it, and
between backtracks `g` only rises (`measure`).

### `TrustedProxies`: a dashboard client's address

`TrustedProxies.clientAddress` gives the dashboards a client's address, for the limit on wrong logins and Scrape now's
record, reading `X-Forwarded-For` only from a listed reverse proxy.

- **`clientAddress_vouched`**: the address is the TCP peer's, or an entry of the header that a listed proxy wrote: the
  peer is listed, and so is every entry to the right of the one it gives.
- **`clientAddress_furthest`**: it reads as far left as that chain of listed proxies goes, stopping at the first entry
  that isn't one, or at the leftmost.
- **`contains_iff`**: a CIDR range holds exactly the addresses of its family whose first `prefixLength` bits are its
  network's, so `masked`'s bit arithmetic trusts nothing outside the block a range names.

The model leaves to the JVM and Guava what they decide (whether text is an IP address, the text forms) and models the
masking bit for bit.

### `RelayBatches`: packing the relayed dashboard's messages

`RelayDiffer` sends an agent's dashboard to the proxy in messages the proxy takes, `RelayCodec.MAX_MESSAGE_BYTES` at
most.

- **`fitCount_spec`** and **`fitCount_greatest`**: `fitCount` is the longest run of a list's first entries that fits a
  budget.
- **`batches_flatten`**, **`batches_nonempty`**, **`batches_fit`**: `batches` puts every row in a message, once and in
  order, leaves no message empty, and fits every message in the limit, given rows that fit alone, as `fitRow` makes
  them.
- **`batches_full`** and **`batches_fewest`**: each message but the last is as full as the limit allows, and no split of
  the rows into messages that fit uses fewer.

### `RelayFeed`: the relayed activity feed

An agent sends its activity feed whole in a full state, and then, in each change, only its new lines over the run of the
feed last sent that it keeps; `RelayCopy` applies them on the proxy.

- **`activityChange_spec`**: a change sends a feed whole, from its start, or its new lines over a run that starts inside
  the feed last sent and is as long as the change says.
- **`relay_roundTrip`**: from the full state a stream opens with, through any updates, the proxy refuses no change for
  its feed, and the feed it holds is the agent's as the agent last sent it: as long as the proxy counts it, and as much
  of its start as the proxy's budgets have room for, all of it when they have room for that many entries.

Neither needs a bound on the agent's feed: the agent's feed limit never passes `RelayCodec.MAX_FEED`, the proxy's
`RelayLimits.FEED` (**`full_limit`**, **`changes_limit`**). The model reuses `RelayBatches`' `fitCount`, takes an entry
the proxy holds as the agent's entry it came from, and leaves the byte budgets and the copy's room to any number.

### `PathEntries`: the proxy's path map

`PathEntries.store` is the only way to change a path's entry. It keeps the index of the paths each agent waits on, and
charges each waiting list to the path budgets.

- **`Inv.store`**, **`run_from_empty`**: from the empty map, through any stores, each agent's set holds exactly the
  paths whose waiting lists name it, no set is empty or repeats a path, and each identity is charged what its paths'
  lists' footprints add up to, whatever `===` says of two lists, so long as it holds only of equal ones.
- **`charged_nonneg`**: so the lists never take an identity's count below zero, which `IdentityBytes.change` would drop.
- **`forgetWaiter_inv`**: `forgetWaiter` takes the agent off every list, changes only the entries of the paths its set
  held, and leaves the index and the charges exact.
- **`withinBudget_spec`**: a list the path budgets have no room for keeps its newest waiters, as many as they have room
  for, or none.

### `SafeNext`: where a login sends the browser

`DashboardServer.safeNext` picks the page a login returns to from `next`, which anyone can write into a link.

- **`safeNext_lands`**: it gives back `next` only when a browser would follow it to this site, to exactly the path
  before its query or fragment, which is one of the site's outside pages or a page of the dashboard other than its
  login page; otherwise it gives the fallback.
- **`fallback_lands`** and **`safeNext_onSite`**: the fallback is a page of this site too, given a home and a base path
  that are paths, so a login sends a browser nowhere else.

The browser is a model of how the WHATWG URL Standard resolves a `Location` against an `http` or `https` page: it
trims C0 controls and spaces from either end, removes tabs and newlines, reads a scheme, reads `//`, or `\` in place of
either `/`, as another host, and resolves `.` and `..` segments, percent-encoded ones included.

### `MergeTexts`: a consolidated path's merged body

`ScrapeDispatch.mergeContentTexts` joins the bodies of a consolidated path's agents into one. An OpenMetrics body ends
with an `# EOF` line, which may appear only once, at the end, and has no empty line.

- **`endsWithEofLine_iff`**: a body ends with an `# EOF` line exactly when its last line is `# EOF`, as
  `Exposition.endsWithEofLine`, which `holdsAnything` and the scrape-now summary ask too, finds it. The merge once
  looked for the end with `endsWith("# EOF")`, so a body whose last line only ended in `# EOF`, as a text-format
  `# HELP` line can, lost that text, and the merged text-format body ended with `# EOF`.
- **`merge_spec`**, **`keep_spec`**, **`keep_prefix`**, **`keep_trimmed`**: no text is lost. The merge of two bodies or
  more is what it keeps of each, the empty ones left out, joined by newlines, then one `# EOF` line exactly when some
  body's last line, without its whitespace at its end, is `# EOF`. What it keeps of a body is the body's start: the body
  without its whitespace at its end, and without that final `# EOF` line and the whitespace before it.
- **`merge_eofLast`**: when no body has an `# EOF` line but its last, the merge has none but its last.
- **`merge_noEmptyLine`**: when no body has an empty line before the whitespace at its end, the merge adds none.
- **`merge_one`**, **`merge_none`**: a single body comes back as it is, and bodies that are all empty give an empty one.

`merge_eofLast` counts a line `# EOF ` as an `# EOF` line, since the merge trims it to one when it comes just before a
body's last. The model takes Kotlin's `Char.isWhitespace` as any test that holds of a newline and not of `F`.

### `PathGlobs`: the path patterns an auth identity loads

`AgentAuthManager.pathGlobs` loads an identity's path patterns (`proxy.auth`'s `paths`) and fails startup on one that
no path the proxy accepts can match, which would leave the identity's agents refused every path the rest didn't match
(December 16 review, #10). A path the proxy accepts is one `ProxyPathManager.formRejection` lets through: its key isn't
blank and `AgentValues.pathProblem` finds nothing in it to refuse. The model leaves out the size limits and the paths
the proxy serves itself, as `pathGlobs` does.

- **`pathGlob_refused`**: a pattern it refuses matches no path the proxy accepts. A blank pattern matches only the blank
  path, and any other it refuses for what `pathProblem` finds once each `?` is an `x`, which every path it matches has
  too: the character, the separator, or the dot segment is the pattern's own.
- **`pathGlob_loaded`**: a pattern it loads is its key, and matches a path the proxy accepts: its key with an `x` for
  each `?`, after a slash.
- **`pathGlob_loads_iff`** and **`pathGlobs_ok_iff`**: so a pattern loads exactly when a path the proxy accepts matches
  it. `pathGlobs` gives every pattern's key exactly when each one loads, and fails otherwise.
- **`isAuthorized_iff`** and **`pathGlobs_ok_iff_matches`**: end to end, with `GlobMatch`'s `globMatches_iff`,
  `AgentIdentity.isAuthorized` lets an identity register a path exactly when it has no patterns or one of them matches
  the path's key, and `pathGlobs` loads an identity's patterns exactly when the matcher matches each key it loads with a
  path the proxy accepts.

This model reads text as UTF-16 code units, as Kotlin and `GlobMatch` do, and decodes code points as
`String.codePointAt` does (`Model.lean` says why). The patterns match by `GlobMatch`'s glob rules (`GlobOver`), over
code units. The JVM's character classes are any tests for which `Classes.Facts` holds, as it does in Java.

### `KeyedThrottle`: the throttle on lines a caller can cause

`KeyedThrottle` lets each key pass once an `interval`, and `maxPassesPerInterval` keys, all together, a window: the
window opens at the first pass after the last one ended, and ends at the first call that reads the clock an `interval`
or more after it opened. `warnThrottled` asks it before every WARN a caller could cause on each call it makes
(December 4 audit, #12).

- **`window_passes`** and **`window_within`**: at most `maxPassesPerInterval` passes are counted in each window, each
  by a call that began less than an interval after the window opened, at a mark no earlier.
- **`span_passes`**: at most `2 · maxPassesPerInterval - 1` passes are made in any span of one interval, however the
  windows fall, since the windows are fixed, not sliding: one can end with its passes just before its interval is up,
  and the next open with as many at once. **`span_attained`**: at `forWarnings`' settings, a run makes 39 in one
  minute, 19 at its 59th second and 20 at its 60th.
- **`key_spaced`**: a key's two passes with no `forget` or eviction of it between are an interval or more apart.
- **`capped_once`** and **`capped_full`**: the cap refuses first (`Admission.CAPPED`) at most one call a window, and
  only once the window holds all its passes; **`passes_unless_full`**: a call whose key's interval is over passes
  unless its window holds them all.

The model takes each call's three reads of the clock in order, and the map's eviction of its eldest key, and `forget`,
as dropping any key at any time, which the theorems hold of all the same (`Model.lean` and `Proof.lean` say more).

### `LoginLimiter`: the dashboards' limit on wrong logins

`LoginLimiter` refuses a login, before its password is looked at, once its address has made `perAddress` wrong ones
within `window`, or every address together `overall`, but for an address that logged in rightly within `knownFor`,
which the overall limit lets through (December 4 audit, #20).

- **`allowed_under`** and **`refused_over`**: a login is let through only when its address has fewer than `perAddress`
  wrong logins within the window, and all addresses together fewer than `overall` or its own is known, and refused only
  when one of those limits is reached.
- **`known_let_in`**: so an address that logged in rightly of late, with fewer than `perAddress` wrong logins within the
  window, is let in however many wrong ones the others have made.
- **`span_overall`** and **`span_address`**: over logins taken one at a time, at most `overall` wrong ones are let
  through in any span of one window, known addresses' aside, and at most `perAddress` of one address's.

The first two bullets hold with any other logins between a login's check and its record. The spans' bounds don't: logins
checked at once all pass before any is recorded, so they can pass a limit together (`Model.lean` has a case; by how
many isn't proven). An address's wrong logins are counted from when its entry was last evicted, which the model
lets happen at any time; the overall count is never evicted. What `recordFailure` returns, whether a wrong login reached
a limit, is modelled but not proven.

### `RelayRows`: the relayed path rows

An agent sends the proxy a row for each of its paths in a full state, and then, in each change, the paths it no longer
has and the rows that changed. `RelayDiffer` builds those, and `RelayCopy` holds as many as its budgets have room for.

- **`relay_rows`**: from the full state a stream opens with, through any changes and full states after it, and whatever
  the budgets decide, the proxy refuses no update for its rows. Once each round's updates are in, every row it holds is
  the agent's row for that path as it is now, but for a retry's countdown and what the proxy cut from it as it came, and
  it holds none of a path the agent no longer has. A path of the agent's it doesn't hold leaves the copy marked as shown
  in part, and it isn't marked so when every row had room and the proxy takes every path.

It assumes the agent's paths are distinct once cut to `RelayCodec.MAX_FIELD_CHARS`, and that `fitRow`, of which the
model holds a copy, leaves a row's path as it is. The model uses `RelayBatches`' `batches`, and takes the encoding, the
decoding, what else `fitRow` cuts, and the footprints as any functions, and the budgets' decisions as any answers, so it
says nothing of how much memory a copy holds.

### `MetricFilter`: dropping metric families

`MetricFilter.filterText` drops metric families from a scrape by name (`agent.filters`), holding a family's comment
lines until its `TYPE` line, or another line, decides whether the family is kept.

- **`filterText_spec`**: the text it gives is the text's lines that the rules in `MetricFilter/Spec.lean` keep, whole
  and in order, and its count is of the lines they drop. The rules look ahead for a family's type and hold nothing, so
  what the filter holds is never lost, repeated, or out of place. **`linesOf_flatten`** and **`keeps_length`**: a text's
  lines joined are the text, and each has one verdict.
- **`family_together`**: a family goes whole. The comment that opens it, its other comments, and the samples that belong
  to it share one verdict, that of its name and of the type its `TYPE` line gives, when only the family's comments come
  before that line; blank lines and comments of no family, such as `# EOF`, are kept. **`belongsToFamily_iff`**: a
  sample belongs when its name is the family's, or the family's and one of the suffixes.
- **`keepFamily_eitherName`**: a counter, or an info family, is judged alike by the name the Prometheus text format
  gives it and the one OpenMetrics does, when the length limit takes the longer.
- **`filterText_size`**: the text it gives encodes to no more bytes than the text did, so `bytesSaved` is never
  negative, given that `textOutcome`, which isn't modelled, decodes strictly, so the text encodes back to the bytes it
  came from.

The model takes what reads a comment's family and type, and a sample's name, as any functions, and the patterns as any
tests of a name, so it says nothing of how a line is parsed or a regex matches. The length limit and the family suffixes
are any values too, so it says nothing of which suffixes the filter knows.

### `PathLedger`: what each identity's paths are counted for

`ProxyPathManager` counts the paths each agent and each auth identity serve, and what each identity's paths hold,
against `proxy.internal`'s path limits and budgets. It changes the counts with each change to its path map rather than
scanning it, which it has got wrong before (December 16 review, #1, #7, and #8).

- **`reach_inv`**: after any registrations, unregistrations, and disconnects, refused ones included, an agent's count is
  the number of paths it serves. An identity's count and bytes are what the agents counted against it add up to, with
  what its waiting lists and metric series hold, and the total is every identity's bytes.
- **`Exact.count_eq`**: so nothing `countPaths` gives back is more than is counted, and no count is ever clamped at
  zero, which would leave the total, which isn't clamped, out of step.
- **`sweep_inv`**: a disconnect leaves the agent on no path. **`nothing_left`**: with no path left, and no list or
  series, every count and charge is zero.
- **`register_within`**: a registration the budgets let through leaves its identity, where one has a budget of its own,
  and every identity together, within them: what `PathBudget.rejection` was asked of is what is then charged, less what
  the registration takes off the path, and what the path was charged while no agent served it.

The model takes as any values the agents a registration finds gone or stale, what it holds, and the refusals other than
the budgets' and those for a consolidation mismatch or a gone agent. The waiting lists, which `PathEntries` proves
exact, what `FreedPaths` keeps of the paths no agent serves, and the metric series are changes to an identity's bytes
between operations that never take back more than they added, but that a registration gives back what `FreedPaths` keeps
of its path. So `register_within` leaves out the list the registration
then stores, which `PathEntries` cuts to fit, and a series recorded between the budgets' check and the charge, since a
series is recorded without the path map's lock.

## Files

Each proof has a directory, `<Name>/`, which `lakefile.toml`'s `roots` and `Proofs.lean`'s imports list (RelayFeed's
and RelayRows' use RelayBatches', PathGlobs' GlobMatch's glob rules, matcher, and proof, and PathLedger's PathEntries'
lemmas on maps and sums), with:

- `Model.lean`: the Kotlin, step for step, with `#guard` checks of cases from its spec, and a copy of each Kotlin
  function it follows.
- `Spec.lean`, in all but four: the definitions the theorems named above use to say what they do of the model, such as
  the rules a glob (`PathGlobs`' too) or the metric filter follows, or what an exact count is.
- `Proof.lean`: the theorems, and the definitions and lemmas that only their proofs use, so what's proven can be read
  without it.

## Keeping the Models in Step

What's proven is the model, so it's only as good as its likeness to the Kotlin. Each `Model.lean` holds a copy of every
function it models between `/- kotlin: <source> <function>` and `-/`, and of each function those call whose work the
model builds in, as `RelayFeed`'s does of `heldActivityOf`; a function whose result the model takes as any value, a
budget, a size, or a test, needs none, since the theorems hold whatever it gives. A property or a constant the model
builds in is copied too, named with its modifiers and `val` (`private const val COUNTER_TYPE`). `LeanModelTest` (in
`unitTest`, so in CI) fails when a copy isn't the function as its source has it, a copy's opening line isn't of that
form, or a model holds no copy. A change to one of those functions therefore needs its copy updated, the model brought
in line with it, and `make lean-checks` run until the proof checks again.

Kotlin indexes a `String` by UTF-16 code unit, and all the models but `GlobMatch`'s and `PathGlobs`' read text as a
`List Char` of code points. Their characters, `?`, `/`, `\`, `%`, `.`, `# EOF`'s, and the controls and whitespace
`safeNext` refuses, are all in the Basic Multilingual Plane, one code unit each, so the theorems hold of the Kotlin over
its code units as they do of the models. `MetricFilter` also compares a name's length with a limit, which it counts in
code units. `GlobMatch` reads code units as the matcher does, and `PathGlobs` since what it proves turns on them.
