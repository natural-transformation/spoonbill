import SpoonbillCore.Listener
import SpoonbillCore.Tables.Codec

namespace SpoonbillCore.Tables
open Listener

private def phase : Phase → String
  | .listening => "Listening" | .unbound => "Unbound" | .draining => "Draining"

private def action : Permit → String
  | .accept => "Accept" | .wait => "Wait" | .stop => "Stop"

def listener : Array String := Id.run do
  let mut result := #[]
  for p in [Phase.listening, .unbound, .draining] do
    for limit in [1, 2, 1024, 2147483647] do
      for c in [0, limit - 1, limit] do
        for s in [0, limit, 2 * limit - c - 1, 2 * limit - c, 2147483647] do
          if s ≤ 2147483647 then
            result := result.push (row [phase p, toString limit, toString c, toString s,
              phase (unbind p), action (permit p limit c s), bool (finished p c s)])
  return result.toList.eraseDups.toArray

end SpoonbillCore.Tables
