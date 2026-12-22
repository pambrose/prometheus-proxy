import Lean.Elab.Command
import GlobMatch.Proof
import KeyedThrottle.Proof
import LoginLimiter.Proof
import MergeTexts.Proof
import MetricFilter.Proof
import PathEntries.Proof
import PathGlobs.Proof
import PathLedger.Proof
import RelayBatches.Proof
import RelayFeed.Proof
import RelayRows.Proof
import SafeNext.Proof
import TrustedProxies.Proof

/-!
# The check of every proof

Fails the build unless every Lean file here is imported above, everything they declare rests on Lean's three standard
axioms alone (no `sorry`, no `native_decide`, and no axiom of the project's), and each proof has the theorems the README
names in bold under its heading, one at least.
-/

open Lean Elab Command

run_cmd do
  let env ← getEnv
  let some root := (System.FilePath.mk (← getFileName)).parent | throwError "no directory to check"
  let files ← System.FilePath.walkDir root fun dir => return dir.fileName != some ".lake"
  let modules := (files.filter (·.extension == some "lean")).map fun file =>
    ((file.withExtension "").components.drop root.components.length).foldl .str .anonymous
  let modules := modules.erase (← getMainModule)
  for module in modules do
    unless (env.getModuleIdx? module).isSome do
      logError m!"{module} isn't imported here, so nothing checks what it declares"
  for module in env.header.moduleNames, data in env.header.moduleData do
    if modules.contains module then
      for name in data.constNames do
        for ax in ← liftCoreM <| collectAxioms name do
          unless [``propext, ``Classical.choice, ``Quot.sound].contains ax do
            logError m!"{name} rests on the axiom {ax}"
  let mut proof := Name.anonymous
  let mut named : NameSet := {}
  for line in ← IO.FS.lines (root / "README.md") do
    if line.startsWith "### `" then proof := ((line.splitOn "`")[1]!).toName
    for bold in (line.splitOn "**`").tail do
      let name := proof ++ ((bold.splitOn "`").head!).toName
      unless (env.getModuleIdxFor? name).any fun module => proof.isPrefixOf env.header.moduleNames[module]! do
        logError m!"The README names {name}, which {proof} doesn't prove"
      named := named.insert proof
  for module in modules do
    unless named.contains module.getRoot do logError m!"The README names no theorem of {module}"
