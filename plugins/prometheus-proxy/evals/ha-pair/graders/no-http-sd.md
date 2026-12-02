---
type: regex
pattern: '(?:^|\n)[^#\n]*http_sd_configs'
match: not_contains
target: {source: file, path: prometheus.yml}
---
