package io.github.brianm998.keylapse.platform

import java.nio.file.Path

fun appResources(): Path? = System.getProperty("compose.application.resources.dir")
    ?.takeIf { it.isNotBlank() }?.let { Path.of(it) }

fun Platform.discoverTools(resources: Path? = appResources()): List<ToolResult> {
    val overrides = Tool.entries.mapNotNull { tool ->
        System.getenv("KEYLAPSE_${tool.name}")?.takeIf { it.isNotBlank() }?.let {
            tool to Path.of(it).toAbsolutePath()
        }
    }.toMap()
    return ToolDiscovery(os, tools, bundled = resources?.resolve("tools"))
        .findAll(overrides, System.getenv("PATH"))
}
