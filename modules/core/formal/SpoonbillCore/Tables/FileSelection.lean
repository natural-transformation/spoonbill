import SpoonbillCore.FileSelection
import SpoonbillCore.Tables.Codec

namespace SpoonbillCore.Tables
open FileSelection

def fileSelection : Array String := Id.run do
  let sizes := [none, some 0, some 1, some 409600, some 9223372036854775807]
  let mut result := #[]
  for unchanged in [false, true] do
    for chosen in sizes do
      for opened in sizes do
        result := result.push (row ["open", bool unchanged, option toString chosen, option toString opened,
          bool (accepts unchanged chosen opened)])
  result := result.push (row ["live", option toString (length .live)])
  for limit in [0, 1, 2, 31] do
    for size in [0, 1, 2, 3, 30, 31, 32] do
      let bytes := List.replicate size (42 : UInt8)
      let answer := (capture limit bytes).map length
      result := result.push (row ["capture", toString limit, toString size, option (option toString) answer])
  return result

end SpoonbillCore.Tables
