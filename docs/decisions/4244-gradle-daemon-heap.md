# 4244: Gradle daemon 2 GB, Kotlin daemon 3 GB

**Decision [DESIGN].** `gradle.properties` sets Gradle `-Xmx2g`, metaspace 1g, Kotlin daemon `-Xmx3g`.

- Why: concurrent builds from several worktrees share one Kotlin daemon; 512 MB ran out (task 4476, runs 24835 and 24842).
- Sizes are well below the RAM of the build Mac (128 GB); the JVM only takes what it uses.
- Revisit if CI runners or contributor machines have too little RAM for these limits, or if OOMs return.
