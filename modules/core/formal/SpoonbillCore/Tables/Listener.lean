import SpoonbillCore.Listener
import SpoonbillCore.Tables.Codec

namespace SpoonbillCore.Tables
open Listener

private def phase : Phase → String
  | .listening => "Listening" | .unbound => "Unbound" | .draining => "Draining"

private def action : Permit → String
  | .accept => "Accept" | .wait => "Wait" | .stop => "Stop"

private def retry : Retry → String
  | .immediate => "Immediate" | .delayed => "Delayed" | .stop => "Stop"

private def activity : Activity → String
  | .live last => toString last
  | .closed => "closed"

def listener : Array String := Id.run do
  let mut result := #[]
  for p in [Phase.listening, .unbound, .draining] do
    for previous in [false, true] do
      result := result.push (row ["retry", phase p, bool previous, retry (failedAccept p previous)])
    for limit in [1, 2, 1024, 2147483647] do
      for c in [0, limit - 1, limit] do
        for s in [0, limit, 2 * limit, 2147483648, 9223372036854775808] do
          result := result.push (row ["capacity", phase p, toString limit, toString c, toString s,
            phase (unbind p), action (permit p limit c), bool (finished p c s)])
  let times := [minLong, -1, 0, 1, 2, maxLong]
  for before in Activity.closed :: times.map Activity.live do
    result := result.push (row ["close", activity before, activity (step before .close)])
    for now in times do
      for bytes in ([-1, 0, 1, 32768] : List Int) do
        result := result.push (row ["move", activity before, long now, long bytes,
          activity (step before (.moved now bytes))])
      for limit in [1, 2, maxLong] do
        result := result.push (row ["check", activity before, long now, long limit,
          activity (step before (.check now limit))])
  return result.toList.eraseDups.toArray

end SpoonbillCore.Tables
