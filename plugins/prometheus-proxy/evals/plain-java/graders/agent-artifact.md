---
type: regex
pattern: '<groupId>\s*com\.pambrose\s*</groupId>\s*<artifactId>\s*prometheus-proxy\s*</artifactId>|<artifactId>\s*prometheus-proxy\s*</artifactId>\s*<groupId>\s*com\.pambrose\s*</groupId>'
target: {source: file, path: pom.xml}
---
