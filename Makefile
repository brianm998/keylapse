# Keylapse developer shortcuts. The scripts and Gradle do the work.
#
#   make develop   compile the app, the command line and the tests (the default)
#   make run       build what changed and start the desktop app
#   make release   build the macOS .dmg (Apple silicon Mac only)
#   make clean     delete the modules' build output and the downloaded packaging tools

SHELL := /bin/bash
GRADLE := . scripts/find-jdk.sh && ./gradlew

.PHONY: develop run release clean
.NOTPARALLEL:

develop:
	$(GRADLE) classes testClasses

run:
	$(GRADLE) :app:run

# Unsigned unless KEYLAPSE_SIGN_IDENTITY is set; see docs/release/macos.md.
# Linux and Windows packages come from the Package workflow on GitHub.
release:
	./scripts/package-mac.sh

clean:
	$(GRADLE) clean
