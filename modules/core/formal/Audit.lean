import Lean
import SpoonbillCore

/-!
Checks what the proofs of the library rest on. It prints a summary line that
starts with `#`, then the name of every theorem that the sources write out,
one per line:

    lake env lean Audit.lean

Lean accepts a proof with `sorry` (it only warns), and `native_decide` trusts
the compiler. Either one shows up as an axiom of the theorem. This check fails
unless every theorem of `SpoonbillCore` rests on Lean's three standard axioms
at most.
-/

open Lean Elab Command

/-- Propositional extensionality, quotient soundness and choice: the axioms of Lean's logic. -/
def standardAxioms : List Name := [``propext, ``Quot.sound, ``Classical.choice]

#eval show CommandElabM Unit from do
  let env ← getEnv
  -- Every theorem that a module of the library declares, also the ones Lean derives.
  let theorems : Array Name := env.constants.fold (init := #[]) fun found name info =>
    match info, env.getModuleIdxFor? name with
    | .thmInfo _, some index =>
      if (`SpoonbillCore).isPrefixOf env.header.moduleNames[index.toNat]! then found.push name else found
    | _, _ => found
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
  -- The first line is the summary; the names follow.
  IO.println s!"# {theorems.size} theorems rest on the standard axioms at most; {written.size} of them are written in the sources"
  for name in written.qsort Name.lt do
    IO.println name
