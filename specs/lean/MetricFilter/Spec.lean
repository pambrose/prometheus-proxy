import MetricFilter.Model

/-!
# What the metric filter keeps

The rules `filterText` is proven against. They look ahead for a family's type, where the filter holds lines back, so
they say what each line's verdict is with nothing held and no text to index.
-/

namespace MetricFilter

/-- A text's lines, each with the newline that ends it. The last has none, and is empty after a final newline. -/
def linesOf : Text → List Text
  | [] => [[]]
  | c :: cs =>
    if c = '\n' then [c] :: linesOf cs
    else
      match linesOf cs with
      | [] => [[c]]
      | l :: ls => (c :: l) :: ls

/-- What a line is to the filter. -/
inductive Kind where
  /-- A comment that opens a family, or goes on with it, with the type a `TYPE` line gives -/
  | comment (family : Text) (type : Option String)
  /-- A sample, with its name -/
  | sample (name : Text)
  /-- A blank line, or a comment that opens no family, such as `# EOF` -/
  | other

/-- A line without its newline, and without a carriage return before it -/
def content (line : Text) : Text :=
  let line := if line.getLast? = some '\n' then line.dropLast else line
  if line.getLast? = some '\r' then line.dropLast else line

def kindOf (cfg : Config) (line : Text) : Kind :=
  let line := (content line).dropWhile cfg.isSpace
  if line = [] then .other
  else if isComment line then
    match cfg.familyComment line with
    | some comment => .comment comment.family comment.type
    | none => .other
  else .sample (cfg.sampleName line)

/-- The type of `family`, from the first `TYPE` line among the comments of it that come next, before any other line. -/
def typeAhead (family : Text) : List Kind → Option String
  | .comment f type :: rest =>
    if f = family then
      match type with
      | some type => some type
      | none => typeAhead family rest
    else none
  | _ => none

/-- Each line's verdict, whether it's kept, given the open family and its verdict. A comment of a family that isn't open
opens it, judged by its name and type. A sample takes the open family's verdict when it belongs to it, and otherwise
closes it and is judged by its own name. Any other line is kept. -/
def verdicts (cfg : Config) (family : Option (Text × Bool)) : List Kind → List Bool
  | [] => []
  | .other :: rest => true :: verdicts cfg family rest
  | .comment f type :: rest =>
    let verdict :=
      match family with
      | some (g, v) => if g = f then v else keepFamily cfg f (typeAhead f (.comment f type :: rest))
      | none => keepFamily cfg f (typeAhead f (.comment f type :: rest))
    verdict :: verdicts cfg (some (f, verdict)) rest
  | .sample name :: rest =>
    match family with
    | some (g, v) =>
      if belongsToFamily cfg name g then v :: verdicts cfg family rest
      else keepFamily cfg name none :: verdicts cfg none rest
    | none => keepFamily cfg name none :: verdicts cfg none rest

/-- The lines whose verdict is to keep them, joined. -/
def keptText (lines : List Text) (keeps : List Bool) : Text :=
  ((lines.zip keeps).filterMap fun (line, keep) => if keep then some line else none).flatten

/-- The verdict of each line of a text -/
def keeps (cfg : Config) (text : Text) : List Bool := verdicts cfg none ((linesOf text).map (kindOf cfg))

/-- Whether a line leaves `family` open -/
def staysIn (cfg : Config) (family : Text) : Kind → Bool
  | .comment f _ => f = family
  | .sample name => belongsToFamily cfg name family
  | .other => true

/-- A line's verdict in an open family whose verdict is `v` -/
def verdictIn (v : Bool) : Kind → Bool
  | .other => true
  | _ => v

end MetricFilter
