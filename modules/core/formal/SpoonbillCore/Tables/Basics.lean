import SpoonbillCore.Versions
import SpoonbillCore.Deadlines
import SpoonbillCore.StorageFence
import SpoonbillCore.Tables.Codec

/-! # Tables of the counters, deadlines and fresh page decisions -/

namespace SpoonbillCore.Tables

open Versions Deadlines

def versionError : VersionError → String
  | .negative => "Negative"
  | .exhausted => "Exhausted"

/-- Longs at every boundary a counter has. -/
def counterValues : List Int :=
  [minLong, minLong + 1, -2, -1, 0, 1, 2, 41, maxLong - 2, maxLong - 1, maxLong]

/-- The four counters share one model, so each row is checked on all four. -/
def versions : Array String := Id.run do
  let mut out := #[row ["initial", long initial]]
  for value in counterValues do
    out := out.push (row ["fromLong", long value, except versionError long (fromLong value)])
  -- `next` is defined on counters; a counter is what `fromLong` accepts.
  for value in counterValues do
    if 0 ≤ value then
      out := out.push (row ["next", long value, except versionError long (next value)])
  return out

def instants : List (Option Int) := [none, some (-5), some 0, some 1, some 2, some 7]

def deadlines : Array String := Id.run do
  let mut out := #[]
  for now in instants do
    for deadline in instants do
      out := out.push (row ["before", nullable time now, nullable time deadline, bool (before now deadline)])
  return out

def storageFence : Array String := Id.run do
  let values := [minLong, -1, 0, 1, 2, maxLong - 1, maxLong]
  let mut out := #[]
  for current in values do
    for requested in values do
      for now in values do
        for deadline in values do
          let args := [long current, long requested, long now, long deadline]
          for (name, check) in [("canClaim", StorageFence.canClaim), ("canExpire", StorageFence.canExpire)] do
            out := out.push (row ([name] ++ args ++ [bool (check current requested now deadline)]))
  return out

end SpoonbillCore.Tables
