import SpoonbillCore.Prelude

/-!
# Text form of the decision tables

`Tables.lean` prints what each model decides for a finite set of inputs. The
Scala checker `spoonbill.core.formal.CheckCoreModels` reads the same rows,
calls the Scala code with the same inputs and compares the answers. A row is
tab-separated: the operation, its arguments, then the model's answer.
-/

namespace SpoonbillCore.Tables

/-- One row of a table. -/
def row (cells : List String) : String := "\t".intercalate cells

/-- A `Long`, or any integer argument. -/
def long (value : Int) : String := toString value

def bool (value : Bool) : String := if value then "true" else "false"

/-- A value that may be missing: `null`. -/
def nullable {α : Type} (encode : α → String) : Option α → String
  | none => "null"
  | some value => encode value

/-- A Scala `Option` without missing parts: `-` is `None`, `+x` is `Some(x)`. -/
def option {α : Type} (encode : α → String) : Option α → String
  | none => "-"
  | some value => "+" ++ encode value

/-- A Scala `Option` as the JVM passes it: `null`, `-`, `+null` or `+x`. -/
def rawOption {α : Type} (encode : α → String) : RawOption α → String
  | .null => "null"
  | .none => "-"
  | .some value => "+" ++ nullable encode value

def uuid (id : Uuid) : String := s!"u{id.n}"

def digest (value : Digest) : String := s!"d{value.n}"

/-- An instant: `t` and its number. -/
def time (value : Int) : String := s!"t{value}"

/-- The answer of a decision: `ok:` and the value, or `err:` and the refusal. -/
def except {ε α : Type} (error : ε → String) (encode : α → String) : Except ε α → String
  | .error refusal => "err:" ++ error refusal
  | .ok value => "ok:" ++ encode value

/-- A factory whose constructor throws `IllegalArgumentException` for `none`. -/
def orThrows {α : Type} (encode : α → String) : Option α → String
  | none => "throws"
  | some value => "ok:" ++ encode value

/-- A factory that returns a Scala `Option`: `none` or `some:` and the value. -/
def found {α : Type} (encode : α → String) : Option α → String
  | none => "none"
  | some value => "some:" ++ encode value

/-- Every pair of two lists, in order. -/
def pairs {α β : Type} (first : List α) (second : List β) : List (α × β) :=
  first.flatMap fun a => second.map fun b => (a, b)

end SpoonbillCore.Tables
