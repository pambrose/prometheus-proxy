---
type: regex
pattern: '(?:^|\n)[^#\n]*(?:__)?metrics_path(?:__)?["'']?:[ \t]*["'']?/billing_metrics\b|^(?=[\s\S]*__metrics_path__)[\s\S]*?\n[^#\n]*replacement:[ \t]*["'']?/billing_metrics\b'
target: {source: file, path: prometheus.yml}
---
