# Lean proofs

Lean 4 proofs that six of the proxy's and agent's functions do what their KDocs say for every input. The TLA+ specs
beside them, in `specs/tla`, model-check the proxy's and agent's concurrency in small configurations; these prove
functions that hold no lock, or that run under one, for all inputs.

`make lean-checks` (from the repo root) builds the proofs, and fails if any of them doesn't check, if a proof is left as
`sorry` (the lakefile makes a warning an error), or if a theorem rests on any axiom beyond Lean's standard three (each
library's root file pins its theorems' axioms). It needs [elan](https://github.com/leanprover/elan), which installs the
toolchain `lean-toolchain` pins the first time it runs. The proofs use core Lean alone, with no Mathlib, and build in
under a minute once the toolchain is installed. `make all-tests` runs them, and so does `make release`, whose
`release-check` fails first when elan isn't installed; CI doesn't.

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
`RelayLimits.FEED` (`full_limit`, `changes_limit`). The model reuses `RelayBatches`' `fitCount`, takes an entry the
proxy holds as the agent's entry it came from, and leaves the byte budgets and the copy's room to any number.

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

## Files

Each proof is a library of its own, `<Name>/` (RelayFeed's uses RelayBatches' `fitCount_spec`), with:

- `Model.lean`: the Kotlin, step for step, with `#guard` checks of cases from its spec, and a copy of each Kotlin
  function it follows.
- `Proof.lean`: the theorems. `GlobMatch/Spec.lean` holds the glob rules the matcher's proof is against.
- `<Name>.lean`: the library's root, which pins the theorems' axioms.

## Keeping the Models in Step

What's proven is the model, so it's only as good as its likeness to the Kotlin. Each `Model.lean` holds a copy of every
function it models between `/- kotlin: <source> <function>` and `-/`, and of each function those call whose work the
model builds in, as `RelayFeed`'s does of `heldActivityOf`; a function whose result the model takes as any value, a
budget, a size, or a test, needs none, since the theorems hold whatever it gives. `LeanModelTest` (in `unitTest`, so in
CI) fails when a copy isn't the function as its source has it, or a model holds no copy. A change to one of those
functions therefore needs its copy updated, the model brought in line with it, and `make lean-checks` run until the
proof checks again.

Kotlin indexes a `String` by UTF-16 code unit and the models read text as a `List Char` of code points. The models'
characters, `*`, `?`, `/`, `\`, `%`, `.`, and the controls and whitespace `safeNext` refuses, are all in the Basic
Multilingual Plane, one code unit each, so the theorems hold of the Kotlin over its code units as they do of the models.
