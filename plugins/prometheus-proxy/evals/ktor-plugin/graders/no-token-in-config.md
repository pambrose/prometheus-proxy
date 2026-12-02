---
type: regex
pattern: '(?:^|\n)[^\n#/]*?token["'']?[ \t]*[:=][ \t]*["'']?(?!-\})[^\s"''$,{}#?]|name:[ \t]*["'']?[\w.-]*token["'']?[ \t]*(?:\n[ \t]*|,[ \t]*)value:[ \t]*["'']?(?!-\})[^\s"''$,{}#?]'
flags: i
match: not_contains
target: {source: file, path: src/main/resources/application.conf}
---
