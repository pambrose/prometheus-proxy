---
type: regex
pattern: '(?:^|\n)[^#\n]*:50051'
match: not_contains
target: {source: file, path: prometheus.yml}
---
