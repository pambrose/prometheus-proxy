import Lean.Elab.Command

/-!
# The axioms a proof rests on

`#standard_axioms`, in a proof's root, fails the build unless everything the proof declares rests on Lean's three
standard axioms alone: no `sorry`, no `native_decide`, and no axiom of the project's. It names the theorems the README
gives, so one renamed or dropped fails the build too.
-/

open Lean Elab Command

elab "#standard_axioms" theorems:ident+ : command => do
  let env ← getEnv
  let root ← getMainModule
  let declared (name : Name) : Bool :=
    (env.getModuleIdxFor? name).any fun module => root.isPrefixOf env.header.moduleNames[module]!
  -- The theorems being the proof's own, the loop below can't have passed for finding nothing to check.
  for id in theorems do
    let name ← liftCoreM <| realizeGlobalConstNoOverloadWithInfo id
    unless declared name do throwErrorAt id m!"{name} isn't declared under {root}"
  for (name, _) in env.constants.map₁ do
    if declared name then
      for ax in ← collectAxioms name do
        unless [``propext, ``Classical.choice, ``Quot.sound].contains ax do
          logError m!"{name} rests on the axiom {ax}"
