---
type: regex
pattern: 'com\.pambrose:prometheus-proxy-ktor|group\s*=\s*"com\.pambrose"[^)]*?name\s*=\s*"prometheus-proxy-ktor"|name\s*=\s*"prometheus-proxy-ktor"[^)]*?group\s*=\s*"com\.pambrose"'
target: {source: file, path: build.gradle.kts}
---
