---
type: regex
pattern: '<prometheus-client\.version>\s*1\.(?:[7-9]|[1-9]\d)\.\d+\s*</prometheus-client\.version>'
target: {source: file, path: pom.xml}
---
