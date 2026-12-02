---
type: regex
pattern: '(?:^|\n)[^#\n]*AGENT_TOKEN'
target: {source: file, path: compose.yaml}
---
