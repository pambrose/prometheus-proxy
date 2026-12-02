---
type: regex
pattern: '(?:^|\n)[^#\n]*hostname:[ \t]*["'']?[^\s"''#]*:8080'
match: not_contains
target: {source: file, path: agent-values.yaml}
---
