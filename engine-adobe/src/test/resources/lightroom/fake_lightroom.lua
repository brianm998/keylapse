-- Stands in for Lightroom, so the real plug-in can be checked with no Adobe program.
-- usage: lua fake_lightroom.lua PLUGIN_FOLDER CATALOG TEMPLATE_FOLDER [FOREIGN_PHOTO]
-- It offers only what the SDK reference lists. What a raw file says decides how its photo behaves; a "render" copies
-- a template. Runs until it is ended.
local plugin, catalogPath, templates, foreign = arg[ 1 ], arg[ 2 ], arg[ 3 ], arg[ 4 ]
local open, run, execute, tasks, writing = io.open, dofile, os.execute, {}, false
_PLUGIN = { path = plugin, id = "io.github.brianm998.keylapse.lightroom" }

local function read( path ) local f = assert( open( path, "rb" ) ) local s = f:read( "*a" ) f:close() return s end
local function exists( path )
	local f = open( path, "rb" )
	if not f then return false end
	local _, _, code = f:read( 0 )
	f:close()
	return code == 21 and "directory" or "file" -- EISDIR
end
local function yield( times ) for _ = 1, times do coroutine.yield() end end

local function newPhoto( path )
	local photo = { says = path == foreign and "" or read( path ) }
	local settings = { Exposure2012 = 0, Temperature = 4000, Tint = 3, WhiteBalance = "As Shot", Sharpness = 40, ColorNoiseReduction = 25 }
	if photo.says ~= "ignored" and path ~= foreign then
		for key, value in string.gmatch( read( ( string.gsub( path, "%.%w+$", ".xmp" ) ) ), 'crs:(%w+)="([^"]+)"' ) do
			settings[ key ] = tonumber( value ) or value
		end
		if settings.Vibrance == 0 then settings.Vibrance = nil end -- a neutral value may be left out
	end
	function photo:getRawMetadata( key ) assert( key == "path" ) return path end
	function photo:getDevelopSettings() return settings end
	return photo
end

local photos = foreign and { newPhoto( foreign ) } or {}
local catalog = {}
function catalog:getPath() return catalogPath end
function catalog:getAllPhotos() return photos end
function catalog:addPhoto( path )
	assert( writing and self == catalog, "addPhoto outside write access" )
	yield( 1 )
	assert( exists( path ) == "file" and read( path ) ~= "unreadable", "format not supported" )
	photos[ #photos + 1 ] = newPhoto( path )
	return photos[ #photos ]
end
function catalog:withWriteAccessDo( _, func ) writing = true func() writing = false return "executed" end

local function progressScope()
	local cancelled = false
	return { cancel = function() cancelled = true end, isCanceled = function() return cancelled end, done = function() end }
end

local modules = {
	LrApplication = { activeCatalog = function() return catalog end, versionString = function() return "fake" end },
	LrFileUtils = { exists = exists, readFile = read },
	LrProgressScope = progressScope,
	LrTasks = {
		pcall = pcall,
		sleep = function( seconds ) yield( math.ceil( seconds / 0.05 ) ) end,
		startAsyncTaskWithoutErrorHandler = function( f ) tasks[ #tasks + 1 ] = coroutine.create( f ) end,
	},
	LrExportSession = function( params )
		local s = params.exportSettings
		assert( s.LR_collisionHandling == "overwrite" and s.LR_export_colorSpace == "sRGB" and not s.LR_size_doConstrain )
		local template = s.LR_format .. s.LR_export_bitDepth
		local suffix = s.LR_format == "TIFF" and ".tif" or ".jpg"
		return { renditions = function( _, options )
			assert( options.stopIfCanceled and options.progressScope )
			local i = 0
			return function()
				if options.progressScope:isCanceled() then return nil end
				i = i + 1
				local photo = params.photosToExport[ i ]
				if not photo then return nil end
				return i, { photo = photo, waitForRender = function()
					yield( photo.says == "slow" and 10 or 1 )
					if photo.says == "userCancels" then options.progressScope:cancel() end
					if photo.says == "damaged" then return false, "dng_error_bad_format" end
					local name = string.match( photo:getRawMetadata( "path" ), "([^/]+)%.%w+$" ) .. suffix
					local f = assert( open( s.LR_export_destinationPathPrefix .. "/" .. name, "wb" ) )
					f:write( read( templates .. "/" .. template ) )
					f:close()
					return true, name
				end }
			end
		end }
	end,
}
function import( name ) return assert( modules[ name ], "not in the fake: " .. name ) end
function require( name ) return run( plugin .. "/" .. name .. ".lua" ) end
-- Names the SDK guide says are missing.
os = { clock = os.clock, date = os.date, time = os.time, tmpname = os.tmpname }
package, collectgarbage, debug = nil, nil, nil

local info = run( plugin .. "/Info.lua" )
assert( info.LrToolkitIdentifier == _PLUGIN.id and info.LrForceInitPlugin and info.LrExportMenuItems.file == "Menu.lua" )
run( plugin .. "/" .. info.LrInitPlugin )
while true do
	for _, task in ipairs( tasks ) do
		if coroutine.status( task ) ~= "dead" then assert( coroutine.resume( task ) ) end
	end
	execute( "sleep 0.05" )
end
