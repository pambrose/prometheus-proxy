---
type: regex
pattern: '^(?=[\s\S]*\n[^#\n]*CERT_CHAIN_PEM)(?=[\s\S]*\n[^#\n]*PRIVATE_KEY_PEM)(?=[\s\S]*\n[^#\n]*TRUST_CERT_COLLECTION_PEM)'
target: {source: file, path: compose.yaml}
---
