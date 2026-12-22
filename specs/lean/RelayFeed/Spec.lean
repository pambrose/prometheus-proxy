import RelayFeed.Model

/-!
# What a change sends
-/

namespace RelayFeed

variable {α : Type}

/-- What a change sends, given the feed `d` last sent: a feed whole, with no run, or its new lines over a run of the
feed last sent, which starts inside it and is as long as the change says. -/
def Sends (d : Differ α) (ch : Change α) (sent : List α) : Prop :=
  (ch.tailFrom = -1 ∧ ch.tailCount = 0 ∧ sent = ch.head) ∨
    (0 ≤ ch.tailFrom ∧ ch.tailFrom.toNat < d.sent.length ∧ 0 < ch.tailCount ∧
      ch.tailCount ≤ d.sent.length - ch.tailFrom.toNat ∧
      sent = ch.head ++ (d.sent.drop ch.tailFrom.toNat).take ch.tailCount)

end RelayFeed
