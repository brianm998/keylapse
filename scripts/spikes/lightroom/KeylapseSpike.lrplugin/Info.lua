-- Test plug-in for the Lightroom Classic spike (docs/spikes/lightroom-classic.md). Not part of Keylapse.
return {
	LrSdkVersion = 8.0,
	LrSdkMinimumVersion = 6.0,
	LrToolkitIdentifier = "io.github.brianm998.keylapse.spike",
	LrPluginName = "Keylapse spike (test only)",
	LrInitPlugin = "Init.lua",
	-- Runs Init.lua when Lightroom starts. The SDK honours this only for a plug-in with a menu item.
	LrForceInitPlugin = true,
	LrExportMenuItems = { title = "Keylapse spike: run the waiting job", file = "RunJob.lua" },
	URLHandler = "UrlHandler.lua",
	VERSION = { major = 0, minor = 1, revision = 0 },
}
