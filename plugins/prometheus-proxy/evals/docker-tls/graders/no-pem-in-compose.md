---
type: regex
pattern: '-{5}BEGIN'
match: not_contains
target: {source: file, path: compose.yaml}
---
