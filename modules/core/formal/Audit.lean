import Lean
import SpoonbillCore

/-!
Checks what the library rests on. It prints two summary lines that start with
`#`, then the name of every theorem that the sources write out, one per line:

    lake env lean Audit.lean

Run it in this directory: it reads the source files of the library.

Three things can make a theorem say less than it seems to, and the build
accepts each of them.

* **An axiom.** Lean accepts a proof with `sorry` (it only warns), and
  `native_decide` trusts the compiler. Either one shows up as an axiom of the
  theorem. This check fails unless every theorem of `SpoonbillCore` rests on
  Lean's three standard axioms at most. It also fails for an axiom that the
  library declares itself.
* **Code that is not the definition.** The tables are printed by running the
  models. `implemented_by` and `extern` make Lean run other code than the
  definition that the theorems are about. `unsafe`, `partial` and `opaque`
  hide a definition from every theorem. This check fails for a constant of
  the library with any of these.
* **A file that Lean never read.** A source file that no module imports is
  not built, so its theorems are not checked. This check fails unless every
  file under `SpoonbillCore` is a module that it has loaded.
-/

open Lean Elab Command

/-- Propositional extensionality, quotient soundness and choice: the axioms of Lean's logic. -/
def standardAxioms : List Name := [``propext, ``Quot.sound, ``Classical.choice]

/-- Why the code that runs for a constant may differ from what the kernel checked, if it may. -/
def escape (env : Environment) (name : Name) (info : ConstantInfo) : Option String :=
  if info.isUnsafe then some "is unsafe: the kernel has not checked it"
  else if (Compiler.getImplementedBy? env name).isSome then
    some "runs other code than its definition (implemented_by)"
  else if isExtern env name then some "runs foreign code (extern)"
  else
    match info with
    | .opaqueInfo _ => some "is opaque (declared with partial or opaque): no theorem reads its definition"
    | .axiomInfo _ => some "is an axiom"
    | _ => none

/-- The module that a source file of the library holds: `SpoonbillCore/A/B.lean` is `SpoonbillCore.A.B`. -/
def moduleOf (file : System.FilePath) : Name :=
  (file.withExtension "").components.foldl Name.mkStr Name.anonymous

#eval show CommandElabM Unit from do
  let env ← getEnv
  let inLibrary (name : Name) : Bool :=
    match env.getModuleIdxFor? name with
    | some index => (`SpoonbillCore).isPrefixOf env.header.moduleNames[index.toNat]!
    | none => false
  -- Every constant that a module of the library declares, also the ones Lean derives.
  let constants : Array (Name × ConstantInfo) := env.constants.fold (init := #[]) fun found name info =>
    if inLibrary name then found.push (name, info) else found
  -- No constant runs other code than the kernel checked, and none is hidden from the theorems.
  let escapes := constants.filterMap fun (name, info) => (escape env name info).map fun why => s!"{name} {why}"
  unless escapes.isEmpty do
    throwError "{"\n".intercalate (escapes.qsort (· < ·)).toList}"
  -- Every source file is a module that was loaded with the library.
  let loaded := env.header.moduleNames
  let sources := (← System.FilePath.walkDir "SpoonbillCore").filter (·.extension == some "lean")
  if sources.isEmpty then
    throwError "No source file found under SpoonbillCore: run the audit in the directory of the library"
  let unread := (sources.push "SpoonbillCore.lean").filter fun file => !loaded.contains (moduleOf file)
  unless unread.isEmpty do
    throwError "No module imports {unread.qsort (·.toString < ·.toString)}: Lean has not checked these files"
  -- Every theorem rests on the standard axioms at most.
  let theorems := constants.filterMap fun (name, info) =>
    match info with
    | .thmInfo _ => some name
    | _ => none
  let mut written : Array Name := #[]
  for name in theorems do
    let axioms ← liftCoreM (collectAxioms name)
    let extra := axioms.filter fun used => !standardAxioms.contains used
    unless extra.isEmpty do
      throwError "{name} rests on {extra}"
    -- A theorem that a person wrote has a place in a source file.
    if !name.isInternal ∧ (← findDeclarationRanges? name).isSome then
      written := written.push name
  if written.isEmpty then
    throwError "No theorem found: the audit checked nothing"
  -- The first lines are the summary; the names follow.
  IO.println s!"# {theorems.size} theorems rest on the standard axioms at most; {written.size} of them are written in the sources"
  IO.println s!"# {constants.size} constants in {sources.size + 1} source files: each runs as its definition says, and none is hidden from the theorems"
  for name in written.qsort Name.lt do
    IO.println name
