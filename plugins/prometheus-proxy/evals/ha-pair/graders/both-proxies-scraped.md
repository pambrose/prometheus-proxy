---
type: regex
pattern: '^(?=[\s\S]*gw-a\.example\.com:8080)(?=[\s\S]*gw-b\.example\.com:8080)'
target: {source: file, path: prometheus.yml}
---
