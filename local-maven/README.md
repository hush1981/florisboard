# Local Maven repository

FlorisBoard v0.5.2 depends on the JetPref snapshot `20251119T222500Z-SNAPSHOT`, which is no longer hosted
on the snapshot server. The artifacts in this directory were rebuilt from the matching source commit
`d6e12dda` of https://github.com/patrickgold/jetpref (Apache-2.0) with one change,
`jetpref-event-loop.patch`: the datastore event loop no longer dies when the caller of a preference
change has already been cancelled. Without it, leaving a screen right after changing a preference (for
example finishing the setup wizard) could stop all preference changes, including restoring a backup,
until the app process was restarted.

Rebuild:

    git clone https://github.com/patrickgold/jetpref && cd jetpref
    git checkout d6e12dda && git apply <this directory>/jetpref-event-loop.patch
    ./gradlew publishToMavenLocal -PprojectVersion=20251119T222500Z-SNAPSHOT \
        -PRELEASE_SIGNING_ENABLED=false -Dmaven.repo.local=<output directory>
