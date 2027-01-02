import SpoonbillCore

/-! The lifetime decisions live in several separate JVM modules. Keep these
tables apart from the pure core suite so it needs no dependencies on them. -/
open SpoonbillCore

def main (args : List String) : IO Unit := do
  let [directory] := args | throw (IO.userError "expected one output directory")
  IO.FS.createDirAll directory
  for (name, rows) in [("file-selection", Tables.fileSelection ++ FileOutput.rows), ("acquisition", Acquisition.rows),
      ("commitment", Commitment.rows), ("connection", Connection.rows), ("listener", Tables.listener),
      ("download", Download.rows), ("response-scope", ResponseScope.rows)] do
    if rows.isEmpty then throw (IO.userError s!"empty table: {name}")
    let path : System.FilePath := directory / s!"{name}.tsv"
    IO.FS.writeFile path (String.intercalate "\n" rows.toList ++ "\n")
    IO.println s!"{name}: {rows.size} rows"
