import SpoonbillCore.Tables.Basics
import SpoonbillCore.Tables.BrowserSlot
import SpoonbillCore.Tables.ViewOwnership
import SpoonbillCore.Tables.Grant
import SpoonbillCore.Tables.Ceremony
import SpoonbillCore.Tables.Presentation
import SpoonbillCore.Tables.ViewKey
import SpoonbillCore.Tables.Replacement
import SpoonbillCore.Tables.Capacity
import SpoonbillCore.Tables.Policy
import SpoonbillCore.Tables.Configuration
import SpoonbillCore.Tables.Digest

/-!
Writes the decision tables of the models, one file per model, into the
directory given as the only argument:

    lake env lean --run Tables.lean <directory>
-/

open SpoonbillCore.Tables

def tables : List (String × Array String) :=
  [("versions", versions), ("deadlines", deadlines), ("storage-fence", storageFence),
    ("browser-slot", browserSlot),
    ("view-ownership", viewOwnership), ("invocation-decision", invocationDecision),
    ("operation-authorization", operationAuthorization), ("browser-ceremony", browserCeremony),
    ("sensitive-presentation", sensitivePresentation), ("view-key", viewKey),
    ("browser-replacement", browserReplacement), ("capacity", capacity),
    ("browser-policy", browserPolicy), ("browser-configuration", browserConfiguration),
    ("sha256-digest", sha256Digest)]

def main (args : List String) : IO UInt32 := do
  match args with
  | [directory] =>
    IO.FS.createDirAll directory
    for (name, rows) in tables do
      let path : System.FilePath := directory / s!"{name}.tsv"
      IO.FS.writeFile path (String.intercalate "\n" rows.toList ++ "\n")
      IO.println s!"{name}: {rows.size} rows"
    return 0
  | _ =>
    IO.eprintln "usage: lake env lean --run Tables.lean <directory>"
    return 2
