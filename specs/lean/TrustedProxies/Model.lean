/-!
# Which address a dashboard request is from

`TrustedProxies` gives the dashboards a client's address, for the limit on wrong logins and Scrape now's record: the
TCP peer's, or, from a peer that's a listed reverse proxy, the one `X-Forwarded-For` names, read from the right.
Each proxy appends the address of the peer it took the request from, so an entry is only as good as the proxy that
wrote it: the rightmost by the peer, each one to its left by the hop to its right.

The model leaves to the JVM and Guava what they decide: whether text is an IP address, which addresses the listed
ranges hold, and the text forms. The CIDR ranges' masking is modeled bit for bit, over each byte's unsigned value.
-/

/- kotlin: src/main/kotlin/io/prometheus/common/dashboard/TrustedProxies.kt clientAddress
fun clientAddress(request: ApplicationRequest): String {
  val peer = request.origin.remoteAddress
  return if (ranges.isEmpty())
    peer
  else
    clientAddress(peer, request.headers.getAll(HttpHeaders.XForwardedFor).orEmpty())
}

fun clientAddress(
  peer: String,
  forwardedFor: List<String>,
): String =
  if (isTrusted(peer))
    forwardedClient(forwardedFor)?.let(InetAddresses::toAddrString) ?: peer
  else
    peer
-/

/- kotlin: src/main/kotlin/io/prometheus/common/dashboard/TrustedProxies.kt forwardedClient
private fun forwardedClient(forwardedFor: List<String>): InetAddress? {
  var client: InetAddress? = null
  for (hop in forwardedFor.flatMap { it.split(',') }.asReversed()) {
    client = addressOf(hop.trim()) ?: return null
    if (!isTrusted(client))
      break
  }
  return client
}
-/

/- kotlin: src/main/kotlin/io/prometheus/common/dashboard/TrustedProxies.kt isTrusted
fun isTrusted(address: String): Boolean = ipAddressOf(address)?.let(::isTrusted) == true

private fun isTrusted(address: InetAddress) = ranges.any { it.contains(address) }
-/

/- kotlin: src/main/kotlin/io/prometheus/common/dashboard/TrustedProxies.kt contains
fun contains(address: InetAddress): Boolean {
  val bytes = address.address
  return bytes.size == network.size && masked(bytes, prefixLength).contentEquals(network)
}
-/

/- kotlin: src/main/kotlin/io/prometheus/common/dashboard/TrustedProxies.kt private const val BYTE_MASK
private const val BYTE_MASK = 0xFF
-/

/- kotlin: src/main/kotlin/io/prometheus/common/dashboard/TrustedProxies.kt masked
private fun masked(
  bytes: ByteArray,
  prefixLength: Int,
): ByteArray =
  ByteArray(bytes.size) { index ->
    val kept = (prefixLength - index * Byte.SIZE_BITS).coerceIn(0, Byte.SIZE_BITS)
    (bytes[index].toInt() and (BYTE_MASK shl (Byte.SIZE_BITS - kept))).toByte()
  }
-/

namespace TrustedProxies

/-- What the model leaves to the JVM and Guava, `α` being an IP address. -/
structure Env (α : Type) where
  /-- `parsed`: text as an IP address, never a name lookup. -/
  parsed : String → Option α
  /-- `addressOf`: an `X-Forwarded-For` entry's address, with or without a port. -/
  addressOf : String → Option α
  /-- `isTrusted(address)`: a listed range holds the address. -/
  trusted : α → Bool
  /-- `InetAddresses.toAddrString`. -/
  format : α → String
  /-- `it.split(',')`. -/
  split : String → List String
  /-- `hop.trim()`. -/
  trim : String → String
  /-- `ranges.isEmpty()`. -/
  noRanges : Bool

variable {α : Type}

/-- `isTrusted(peer)`: text that's an IP address a listed range holds. -/
def Env.trustedText (e : Env α) (text : String) : Bool :=
  match e.parsed text with
  | some a => e.trusted a
  | none => false

/-- A hop's address: `addressOf(hop.trim())`. -/
def Env.hopAddress (e : Env α) (hop : String) : Option α := e.addressOf (e.trim hop)

/-- The hops, right to left: `forwardedFor.flatMap { it.split(',') }.asReversed()`. -/
def Env.hops (e : Env α) (forwardedFor : List String) : List String := (forwardedFor.flatMap e.split).reverse

/-- `forwardedClient`'s loop, `client` the last address it read. -/
def walk (e : Env α) : Option α → List String → Option α
  | client, [] => client
  | _, hop :: rest =>
    match e.hopAddress hop with
    | none => none
    | some a => if e.trusted a then walk e (some a) rest else some a

def forwardedClient (e : Env α) (forwardedFor : List String) : Option α := walk e none (e.hops forwardedFor)

/-- `clientAddress(peer, forwardedFor)`. -/
def clientAddress (e : Env α) (peer : String) (forwardedFor : List String) : String :=
  if e.trustedText peer then ((forwardedClient e forwardedFor).map e.format).getD peer else peer

/-- `clientAddress(request)`: the peer while no proxy is listed. -/
def requestClientAddress (e : Env α) (peer : String) (forwardedFor : List String) : String :=
  if e.noRanges then peer else clientAddress e peer forwardedFor

/-- `masked`'s byte, for the byte's unsigned value `b`:
`(bytes[index].toInt() and (BYTE_MASK shl (8 - kept))).toByte()`.
`toInt()` sign-extends a negative byte, which sets only bits 8 and up, and `toByte()` drops those, so the unsigned value
gives the same byte. -/
def maskedByte (b kept : Nat) : Nat := (b &&& (0xFF <<< (8 - kept))) % 256

/-- `masked`: each byte's bits past the first `prefixLength` of the address cleared. Kotlin's
`(prefixLength - index * 8).coerceIn(0, 8)` is Nat's truncating subtraction, then the cap at 8. -/
def masked (bytes : List Nat) (prefixLength : Nat) : List Nat :=
  bytes.mapIdx fun index b => maskedByte b (min (prefixLength - index * 8) 8)

/-- `AddressRange.contains`. -/
def contains (network : List Nat) (prefixLength : Nat) (address : List Nat) : Bool :=
  address.length == network.length && masked address prefixLength == network

/-- Bit `i` of an address, counted from the first byte's most significant bit. -/
def bit (bytes : List Nat) (i : Nat) : Bool := (bytes.getD (i / 8) 0).testBit (7 - i % 8)

/-! Cases from `TrustedProxiesTest`, over a stand-in for the JVM: the addresses below are IP addresses, a port after a
colon is dropped, and the proxies are those in 10.0.0.0/8. -/

def addresses : List String := ["10.0.0.5", "10.1.2.3", "10.1.0.9", "203.0.113.7", "198.51.100.9"]

def sample : Env String where
  parsed text := if text ∈ addresses then some text else none
  addressOf hop := let host := (hop.splitOn ":").headD hop; if host ∈ addresses then some host else none
  trusted address := address.startsWith "10."
  format := id
  split text := text.splitOn ","
  trim text := text.trimAscii.toString
  noRanges := false

-- The client a listed proxy names, read from the right past each listed proxy, and no further.
#guard requestClientAddress sample "10.0.0.5" ["198.51.100.9, 203.0.113.7"] == "203.0.113.7"
#guard requestClientAddress sample "10.0.0.5" ["203.0.113.7, 10.1.2.3"] == "203.0.113.7"
#guard requestClientAddress sample "10.0.0.5" ["203.0.113.7", "10.1.2.3"] == "203.0.113.7"
#guard requestClientAddress sample "10.0.0.5" ["198.51.100.9,203.0.113.7 ,10.1.2.3 , 10.1.0.9"] == "203.0.113.7"
-- Every hop a listed proxy: the leftmost.
#guard requestClientAddress sample "10.0.0.5" ["10.1.0.9, 10.1.2.3"] == "10.1.0.9"
-- An entry that isn't an address, where the walk reads it, leaves the peer.
#guard requestClientAddress sample "10.0.0.5" [""] == "10.0.0.5"
#guard requestClientAddress sample "10.0.0.5" ["203.0.113.7, garbage, 10.1.2.3"] == "10.0.0.5"
#guard requestClientAddress sample "10.0.0.5" ["garbage, 203.0.113.7"] == "203.0.113.7"
#guard requestClientAddress sample "10.0.0.5" ["203.0.113.7:51000"] == "203.0.113.7"
-- A peer that isn't listed, or isn't an address, is the client whatever it says.
#guard requestClientAddress sample "203.0.113.7" ["198.51.100.9"] == "203.0.113.7"
#guard requestClientAddress sample "unknown" ["203.0.113.7"] == "unknown"
-- With no proxy listed, the header isn't read.
#guard requestClientAddress { sample with noRanges := true } "10.0.0.5" ["203.0.113.7"] == "10.0.0.5"

-- The masking, and a range's membership.
#guard masked [10, 1, 2, 3] 16 == [10, 1, 0, 0]
#guard masked [10, 255, 2, 3] 12 == [10, 240, 0, 0]
#guard masked [10, 1, 2, 3] 32 == [10, 1, 2, 3]
#guard masked [0xAB, 0xCD] 0 == [0, 0]
#guard contains [10, 1, 0, 0] 16 [10, 1, 200, 7]
#guard !contains [10, 1, 0, 0] 16 [10, 2, 0, 1]
#guard !contains [10, 1, 0, 0] 16 [10, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0]
#guard contains [10, 0, 0, 5] 32 [10, 0, 0, 5]
#guard !contains [10, 0, 0, 5] 32 [10, 0, 0, 6]

end TrustedProxies
