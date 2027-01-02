package io.github.brianm998.keylapse.verify

/** True when this looks like a run nobody is watching: CI, or a MASON pipeline. Photoshop and Lightroom are never started then. */
fun isAutomatedRun(env: Map<String, String> = System.getenv()): Boolean =
    env["CI"]?.isNotBlank() == true || env.keys.any { it.startsWith("MASON") }
