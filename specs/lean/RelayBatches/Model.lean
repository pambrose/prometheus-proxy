/-!
# How the agent packs the relay's messages

An agent showing its dashboard on the proxy sends its state in `DashboardUpdate` messages of at most
`maxMessageBytes` (`RelayCodec.MAX_MESSAGE_BYTES`), which the proxy's marshaller refuses unparsed past that. Two
functions of `RelayDiffer` do the packing: `fitCount`, how many of a list's first entries fit in a budget, which sizes
a full state's feed, a change's feed, and a change's rows, and `batches`, which packs the rows a `start` or a `change`
can't hold into `paths` messages.

The model takes each entry's encoded size, `CodedOutputStream.computeMessageSize`, as given, and Kotlin's `Int` as a
natural number: no sum overflows, as `fitCount` stops once its sum passes the budget, and `batches` once a message's
would pass `maxMessageBytes`, each well under `Int.MAX_VALUE` while every entry is smaller than a message.
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/relay/RelayDiffer.kt fitCount
private fun fitCount(
  entries: List<MessageLite>,
  upTo: Int,
  budget: Int,
  field: Int,
): Int {
  var used = 0
  var count = 0
  while (count < upTo) {
    used += CodedOutputStream.computeMessageSize(field, entries[count])
    if (used > budget) break
    count++
  }
  return count
}
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/relay/RelayDiffer.kt batches
private fun batches(rows: List<RelayPath>): List<DashboardUpdate> {
  val updates = mutableListOf<DashboardUpdate>()
  var batch = mutableListOf<RelayPath>()
  var size = envelopeBytes
  for (row in rows) {
    val added = CodedOutputStream.computeMessageSize(RelayPaths.PATHS_FIELD_NUMBER, row)
    if (batch.isNotEmpty() && size + added > maxMessageBytes) {
      updates += pathsUpdate(batch)
      batch = mutableListOf()
      size = envelopeBytes
    }
    batch += row
    size += added
  }
  if (batch.isNotEmpty()) updates += pathsUpdate(batch)
  return updates
}
-/

/- kotlin: src/main/kotlin/io/prometheus/agent/relay/RelayDiffer.kt pathsUpdate
private fun pathsUpdate(rows: List<RelayPath>): DashboardUpdate =
  update {
    paths = relayPaths { this.paths.addAll(rows) }
  }
-/

namespace RelayBatches

variable {β : Type}

/-- The bytes `entries` take, `size` each's encoded size as a repeated field. -/
def total (size : β → Nat) (entries : List β) : Nat := (entries.map size).sum

/-- `fitCount`'s loop, from `count` entries using `used` bytes. Kotlin's `entries[count]` would throw past the list's
end; every caller passes an `upTo` no larger than the list, which the theorems assume, so `getD`'s default is never
read. -/
def fitLoop (sizes : List Nat) (upTo budget : Nat) (used count : Nat) : Nat :=
  if count < upTo then
    let used := used + sizes.getD count 0
    if used > budget then count else fitLoop sizes upTo budget used (count + 1)
  else count
termination_by upTo - count

/-- `fitCount(entries, upTo, budget, field)`, `sizes` the entries' encoded sizes as field `field`. -/
def fitCount (sizes : List Nat) (upTo budget : Nat) : Nat := fitLoop sizes upTo budget 0 0

/-- `batches`' loop: `updates` the messages made, `batch` the rows of the next, `size` its bytes so far, and `rows`
those left. A row that would take a message with rows in it past `maxMessageBytes` closes it and starts the next. -/
def loop (envelope max : Nat) (size : β → Nat) :
    List (List β) → List β → Nat → List β → List (List β)
  | updates, batch, _, [] => if !batch.isEmpty then updates ++ [batch] else updates
  | updates, batch, used, row :: rest =>
    if !batch.isEmpty && used + size row > max then
      loop envelope max size (updates ++ [batch]) [row] (envelope + size row) rest
    else loop envelope max size updates (batch ++ [row]) (used + size row) rest

/-- `batches(rows)`: each message's rows, a message starting at `envelope` bytes, its agent ID and its oneof's tag and
length prefix (`envelopeBytes`). -/
def batches (envelope max : Nat) (size : β → Nat) (rows : List β) : List (List β) :=
  loop envelope max size [] [] envelope rows

/-! Cases over rows that are their own sizes. -/

#guard fitCount [3, 4, 5] 3 7 == 2
#guard fitCount [3, 4, 5] 3 6 == 1
#guard fitCount [3, 4, 5] 3 12 == 3
#guard fitCount [3, 4, 5] 2 100 == 2
#guard fitCount [8, 1] 2 7 == 0
#guard fitCount [] 0 7 == 0
#guard batches 2 10 id [3, 4, 5, 1, 7] == [[3, 4], [5, 1], [7]]
#guard batches 2 10 id [8, 8, 8] == [[8], [8], [8]]
#guard batches 2 10 id [1, 1, 1, 1, 1, 1, 1, 1, 1] == [[1, 1, 1, 1, 1, 1, 1, 1], [1]]
#guard batches 2 10 id ([] : List Nat) == []

end RelayBatches
