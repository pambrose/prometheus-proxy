---
type: regex
pattern: '(?:token|Token|TOKEN)[ \t]*(?:=|\()[ \t]*"(?![A-Z][A-Z0-9_]*")[^"$\s]+"'
match: not_contains
target: {source: file, path: src/main/java/com/example/orders/OrdersApplication.java}
---
