---
type: regex
pattern: '(?:^|\n)(?![ \t]*(?://|/\*|\*))[^\n]*?(?:fromEnvironment\s*\(\s*\)|System\s*\.\s*getenv\s*\()'
target: {source: file, path: src/main/kotlin/com/example/Application.kt}
---
