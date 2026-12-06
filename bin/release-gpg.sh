#!/usr/bin/env bash
# gpg, handed the release key's passphrase from the macOS keychain entry gradle-signing-password (account gpg-signing).
# The passphrase goes to gpg on a file descriptor of its own, 3, so it is never in an environment variable, an argument,
# or the standard input, which carries what gpg signs. The Makefile's release targets sign with it, and name it the
# publishing Gradle builds' signing.gnupg.executable, so a build is given only the key's fingerprint, never the key or
# its passphrase (December 4 audit, #9).
#
# Its arguments are gpg's; it adds only the batch and loopback options that let gpg take the passphrase without asking.
set -euo pipefail

exec gpg --batch --pinentry-mode loopback --passphrase-fd 3 "$@" \
  3< <(security find-generic-password -a gpg-signing -s gradle-signing-password -w)
