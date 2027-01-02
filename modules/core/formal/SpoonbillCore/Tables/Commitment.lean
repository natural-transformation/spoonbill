import SpoonbillCore.Commitment

namespace SpoonbillCore.Commitment

private def result : Step → String
  | .emit n => s!"emit {n}"
  | .hold => "hold"
  | .skip => "skip"
  | .complete => "complete"
  | .short => "short"
  | .surplus => "surplus"

private def outcome : Staging → String
  | .append b => s!"append {b.bytes} {b.empty}"
  | .commit => "commit"
  | .tooLarge => "large"
  | .tooManyEmpty => "empty"

def rows : Array String := Id.run do
  let mut out := #[]
  for code in ([-2147483648, -1, 0, 100, 101, 199, 200, 204, 299, 520, 599, 600, 2147483647] : List Int) do
    out := out.push s!"status\t{code}\t{isFinal code}"
  let values := [0, 1, 2, 3, 65536, 8388608, 2147483647, 9223372036854775806, 9223372036854775807]
  for input in none :: values.map some do
    let size := input.elim "eof" toString
    out := out.push s!"checking\t{size}\t{result (fixed .checking input)}"
    for left in values do
      if left > 0 then
        out := out.push s!"fixed\t{left}\t{size}\t{result (fixed (.reading left) input)}"
      if left ≤ 2147483647 then
        for empty in [0, 1, 2, 65536] do
          out := out.push s!"stage\t{left}\t{empty}\t{size}\t{outcome (stage ⟨left, empty⟩ input)}"
  return out

end SpoonbillCore.Commitment
