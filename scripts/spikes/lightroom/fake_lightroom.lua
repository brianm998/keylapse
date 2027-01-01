-- Stands in for Lightroom so the plug-in can be checked with no Adobe program.
-- usage: lua fake_lightroom.lua PLUGIN_FOLDER CATALOG ENTRY(Init|UrlHandler) SIDECAR(read|ignore) [FOREIGN_PHOTO]
-- It offers only what the SDK guide lists as available. Exported "TIFFs" are empty files.
local plugin, catalogPath, entry, sidecar, foreign = arg[ 1 ], arg[ 2 ], arg[ 3 ], arg[ 4 ], arg[ 5 ]
local open, realRequire, tasks, clock, writing = io.open, dofile, {}, 0, false
_PLUGIN = { path = plugin, id = "io.github.brianm998.keylapse.spike" }

local function exists( path ) local f = open( path, "r" ) if f then f:close() end return f ~= nil end
local function newPhoto( path )
	local photo, settings = {}, { Exposure2012 = 0, Temperature = 4000, Tint = 0 }
	if sidecar == "read" and path ~= foreign then
		local xmp = open( string.gsub( path, "%.%w+$", ".xmp" ), "r" ):read( "*a" )
		for key in pairs( settings ) do settings[ key ] = tonumber( string.match( xmp, "crs:" .. key .. '="([^"]+)"' ) ) end
	end
	function photo:getRawMetadata( key ) assert( key == "path" ) return path end
	function photo:getDevelopSettings() return settings end
	function photo:applyDevelopPreset( preset ) assert( writing ) for k, v in pairs( preset ) do settings[ k ] = v end end
	return photo
end

local photos = foreign and { newPhoto( foreign ) } or {}
local catalog = {}
function catalog:getPath() return catalogPath end
function catalog:getAllPhotos() return photos end
function catalog:addPhoto( path )
	assert( writing and exists( path ), "addPhoto outside write access, or no such file" )
	photos[ #photos + 1 ] = newPhoto( path )
	return photos[ #photos ]
end
function catalog:withWriteAccessDo( _, func ) writing = true func() writing = false return "executed" end

local modules = {
	LrApplication = {
		activeCatalog = function() return catalog end,
		versionString = function() return "fake" end,
		addDevelopPresetForPlugin = function( _, _, value ) return value end,
	},
	LrDate = { currentTime = function() clock = clock + 1 return clock end },
	LrFileUtils = { exists = exists, readFile = function( p ) return open( p, "r" ):read( "*a" ) end },
	LrTasks = {
		pcall = pcall,
		sleep = function() coroutine.yield() end,
		startAsyncTaskWithoutErrorHandler = function( f ) tasks[ #tasks + 1 ] = coroutine.create( f ) end,
	},
	LrExportSession = function( params )
		local s = params.exportSettings
		assert( s.LR_format == "TIFF" and s.LR_export_bitDepth == 16 and s.LR_collisionHandling ~= "ask" )
		return { doExportOnCurrentTask = function()
			for _, photo in ipairs( params.photosToExport ) do
				local name = string.match( photo:getRawMetadata( "path" ), "([^/]+)%.%w+$" )
				open( s.LR_export_destinationPathPrefix .. "/" .. name .. ".tif", "w" ):close()
			end
		end }
	end,
}
function import( name ) return assert( modules[ name ], "not in the fake: " .. name ) end
function require( name ) return realRequire( plugin .. "/" .. name .. ".lua" ) end
-- Names the SDK guide says are missing.
os = { clock = os.clock, date = os.date, time = os.time, tmpname = os.tmpname }
package, collectgarbage, debug = nil, nil, nil

local info = realRequire( plugin .. "/Info.lua" )
assert( info.LrToolkitIdentifier == _PLUGIN.id and info.LrInitPlugin == "Init.lua" and info.URLHandler == "UrlHandler.lua" )
local result = realRequire( plugin .. "/" .. entry .. ".lua" )
if entry == "UrlHandler" then result.URLHandler( "lightroom://" .. _PLUGIN.id .. "/run" ) end
local i = 1
while tasks[ i ] do
	for _ = 1, 5 do
		if coroutine.status( tasks[ i ] ) == "dead" then break end
		local ok, message = coroutine.resume( tasks[ i ] )
		assert( ok, message )
	end
	i = i + 1
end
