-- Keylapse's own Lightroom Classic plug-in. Keylapse copies it into Lightroom's Modules folder for one export
-- and removes it afterwards. Without the session.txt that Keylapse writes beside it, it does nothing.
return {
	LrSdkVersion = 8.0,
	LrSdkMinimumVersion = 6.0,
	LrToolkitIdentifier = "io.github.brianm998.keylapse.lightroom",
	LrPluginName = "Keylapse export",
	LrInitPlugin = "Init.lua",
	-- Runs Init.lua when Lightroom starts. The SDK honours this only for a plug-in with a menu item.
	LrForceInitPlugin = true,
	LrExportMenuItems = { title = "About Keylapse export", file = "Menu.lua" },
	VERSION = { major = 1, minor = 0, revision = 0 },
}
