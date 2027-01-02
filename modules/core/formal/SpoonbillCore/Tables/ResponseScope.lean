import SpoonbillCore.ResponseScope

namespace SpoonbillCore.ResponseScope

private def histories : Nat → List String
  | 0 => [""]
  | n + 1 => "" :: (histories n).flatMap (fun word => ["a" ++ word, "b" ++ word, "e" ++ word])

/-- `a` offers a new withdrawal, `b` hands off an existing obligation,
    `e` ends the write. Record both *when* and *which* release runs. -/
private def trace (s : State) (i : Nat) : List Char → List String
  | [] => []
  | c :: cs =>
    let event := if c = 'a' then Event.offer i else if c = 'b' then Event.owe i else Event.finish
    let (next, releases) := step s event
    (releases.map (fun id => s!"{i}:{id}")) ++ trace next (i + 1) cs

def rows : Array String := Id.run do
  let mut out := #[]
  for word in histories 5 do
    let events := word ++ "ee"
    let sent := trace (.running []) 0 events.toList
    out := out.push (events ++ "\t" ++ if sent.isEmpty then "-" else ",".intercalate sent)
  return out

end SpoonbillCore.ResponseScope
