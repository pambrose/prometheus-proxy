---
type: regex
pattern: 'endpoints["'']?[ \t]*[:=]?[ \t]*\[[^\]]*gw-a\.example\.com[^\]]*gw-b\.example\.com'
target: {source: file, path: agent.conf}
---
