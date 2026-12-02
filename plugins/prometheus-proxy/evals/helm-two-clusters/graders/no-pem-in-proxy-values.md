---
type: regex
pattern: '-{5}BEGIN'
match: not_contains
target: {source: file, path: proxy-values.yaml}
---
