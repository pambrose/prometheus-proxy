---
type: regex
pattern: '(?:^|\n)[^#\n/]*\bfilters["'']?\s*[:=]?\s*\['
target: {source: file, path: agent.conf}
---
