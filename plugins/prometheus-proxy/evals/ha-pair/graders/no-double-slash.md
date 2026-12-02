---
type: regex
pattern: '(?:^|\n)[^#\n]*(?:(?:__)?metrics_path(?:__)?|replacement)["'']?:[ \t]*["'']?//'
match: not_contains
target: {source: file, path: prometheus.yml}
---
