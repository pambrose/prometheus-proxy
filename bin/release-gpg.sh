#!/usr/bin/env bash
# gpg, as the release signs with it. Nothing stores the release key's passphrase, no keychain entry, file, or
# environment variable: gpg-agent asks for it, in the terminal, when a release first signs (the Makefile's _unlock-gpg,
# which every signing target runs first), and holds it in memory for the signing that follows. The publishing Gradle
# build, which names this its signing.gnupg.executable, runs gpg with no terminal to ask on, so it signs with what the
# agent holds. A build is given only the key's fingerprint, never the key or its passphrase (December 4 audit, #9).
#
# Its arguments are gpg's; it adds only the batch option, so gpg itself never stops for a question, though the agent
# still asks for the passphrase.
set -euo pipefail

exec gpg --batch "$@"
