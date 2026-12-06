#!/usr/bin/env bash
# gpg, handed the release signing key's passphrase from the macOS keychain entry gradle-signing-password (account
# gpg-signing), which make's _check-gpg-env checks. The passphrase goes to gpg on a file descriptor of its own, 3, so it
# is never in an environment variable, an argument, or the standard input, which carries what gpg signs.
#
# make's publish targets name it as the Gradle build's signing.gnupg.executable, so the build that publishes, and the
# third-party plugins that run in it, are given only the key's ID, never the key or its passphrase (December 4 audit,
# #9). release-sums signs the GitHub release's SHA256SUMS with it, and _check-gpg-env makes a signature with it to check
# the passphrase before a release publishes anything.
#
# Its arguments are gpg's; it adds only the batch and loopback options that let gpg take the passphrase without asking.
set -euo pipefail

exec gpg --batch --pinentry-mode loopback --passphrase-fd 3 "$@" \
  3< <(security find-generic-password -a gpg-signing -s gradle-signing-password -w)
