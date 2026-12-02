---
type: regex
pattern: '(?:^|\n)[ \t]*(?![ \t]|//|#)[^\n]*?["'']\^?(?:go|process)_\*?\$?["'']'
match: not_contains
target: {source: file, path: agent.conf}
---
