-- Keylapse and this plug-in exchange small text files in one private folder, named in session.txt:
--   alive.txt     written every few seconds by Keylapse: the time. Too old, or gone: stop.
--   stop.txt      written by Keylapse: stop after the photo being made
--   job-N.txt     written by Keylapse in one step. Lines: OUT folder | FORMAT name | PHOTO number path setting=value...
--   status.txt    written here: READY version | REFUSED reason | STOPPED
--   result-N.txt  written here: ADDED number | RESULT number OK | RESULT number ERROR reason, and last
--                 END | CANCELLED | FAILED reason
-- Fields are separated by tabs. Nothing here is proof that a file is good; Keylapse opens every one.
local LrApplication = import "LrApplication"
local LrExportSession = import "LrExportSession"
local LrFileUtils = import "LrFileUtils"
local LrProgressScope = import "LrProgressScope"
local LrTasks = import "LrTasks"

KeylapseExport = {}

local MAX_AGE = 120 -- seconds without a sign of life from Keylapse
local session -- { folder, catalogs }
local added = 0 -- photos this plug-in put in the catalog

local function readLines( path )
	local lines = {}
	if LrFileUtils.exists( path ) ~= "file" then return lines end
	for line in string.gmatch( LrFileUtils.readFile( path ) or "", "[^\r\n]+" ) do lines[ #lines + 1 ] = line end
	return lines
end

local function append( name, ... )
	local parts = {}
	for i = 1, select( "#", ... ) do
		parts[ i ] = string.gsub( tostring( ( select( i, ... ) ) ), "[%c]", " " )
	end
	local f = assert( io.open( session.folder .. "/" .. name, "a" ) )
	f:write( table.concat( parts, "\t" ), "\n" )
	f:close()
end

-- session.txt: the folder, then the catalog's path in each way the system may spell its accents.
local function readSession()
	local lines = readLines( _PLUGIN.path .. "/session.txt" )
	if #lines < 2 or LrFileUtils.exists( lines[ 1 ] ) ~= "directory" then return nil end
	local catalogs = {}
	for i = 2, #lines do catalogs[ lines[ i ] ] = true end
	return { folder = lines[ 1 ], catalogs = catalogs }
end

local function abandoned()
	local written = tonumber( readLines( session.folder .. "/alive.txt" )[ 1 ] or "" )
	return not written or os.time() - written > MAX_AGE
end

local function mustStop()
	if LrFileUtils.exists( session.folder .. "/stop.txt" ) then return true end
	if not abandoned() then return false end
	-- Right after the computer wakes up, Keylapse may not have had its turn yet.
	LrTasks.sleep( 10 )
	return abandoned()
end

-- Never touch a catalog of the user's: it must be the one Keylapse made, holding only what was added here.
local function refusal()
	local catalog = LrApplication.activeCatalog()
	if not session.catalogs[ catalog:getPath() ] then return "another catalog is open" end
	if #catalog:getAllPhotos() ~= added then return "the catalog holds photos that Keylapse did not add" end
	return nil
end

local function split( line )
	local parts = {}
	for part in string.gmatch( line .. "\t", "([^\t]*)\t" ) do parts[ #parts + 1 ] = part end
	return parts
end

local function readJob( path )
	local job = { photos = {} }
	for _, line in ipairs( readLines( path ) ) do
		local parts = split( line )
		if parts[ 1 ] == "OUT" then job.out = parts[ 2 ]
		elseif parts[ 1 ] == "FORMAT" then job.format = parts[ 2 ]
		elseif parts[ 1 ] == "PHOTO" then
			local item = { number = parts[ 2 ], raw = parts[ 3 ], settings = {} }
			for i = 4, #parts do
				local key, value = string.match( parts[ i ], "^(%w+)=(.*)$" )
				if not key then error( "Bad setting in the job", 0 ) end
				item.settings[ #item.settings + 1 ] = { key = key, value = value }
			end
			job.photos[ #job.photos + 1 ] = item
		else error( "Bad line in the job", 0 ) end
	end
	if not job.out or not job.format or #job.photos == 0 then error( "The job is not complete", 0 ) end
	return job
end

local TOLERANCE = { Exposure2012 = 0.011, Temperature = 1.01, Tint = 1.01 }

-- Why the photo did not take the settings in its sidecar, or nil. A setting Lightroom leaves out counts as 0.
local function ignoredSetting( photo, settings )
	local now = photo:getDevelopSettings()
	for _, s in ipairs( settings ) do
		local value = now[ s.key ]
		local wanted = tonumber( s.value )
		local same
		if not wanted then
			same = value == s.value
		else
			if value == nil and s.key ~= "Temperature" then value = 0 end
			same = type( value ) == "number" and math.abs( value - wanted ) <= ( TOLERANCE[ s.key ] or 0.5 )
		end
		if not same then
			return "Lightroom did not use " .. s.key .. " " .. s.value .. " (it has " .. tostring( value ) .. ")"
		end
	end
	return nil
end

local function exportSettings( job )
	local settings = {
		LR_exportServiceProvider = "com.adobe.ag.export.file",
		LR_export_destinationType = "specificFolder",
		LR_export_destinationPathPrefix = job.out,
		LR_export_useSubfolder = false,
		LR_collisionHandling = "overwrite", -- "ask" would open a dialog; the folder is new and empty
		LR_reimportExportedPhoto = false,
		LR_renamingTokensOn = false,
		LR_extensionCase = "lowercase",
		LR_export_colorSpace = "sRGB",
		LR_size_doConstrain = false,
		LR_outputSharpeningOn = false,
		LR_useWatermark = false,
		LR_includeVideoFiles = false,
		LR_embeddedMetadataOption = "all",
	}
	if job.format == "JPEG" then
		settings.LR_format = "JPEG"
		settings.LR_export_bitDepth = 8
		settings.LR_jpeg_quality = 1
		settings.LR_jpeg_useLimitSize = false
	elseif job.format == "TIFF16" or job.format == "TIFF8" then
		settings.LR_format = "TIFF"
		settings.LR_export_bitDepth = job.format == "TIFF16" and 16 or 8
		settings.LR_tiff_compressionMethod = "compressionMethod_None"
		settings.LR_tiff_preserveTransparency = false
	else
		error( "Unknown format " .. job.format, 0 )
	end
	return settings
end

-- Returns "END" or "CANCELLED".
local function run( job, log )
	local why = refusal()
	if why then error( why, 0 ) end
	local catalog = LrApplication.activeCatalog()
	local status = catalog:withWriteAccessDo( "Keylapse: add photos", function()
		for _, item in ipairs( job.photos ) do
			if mustStop() then return end
			local ok, photo = LrTasks.pcall( function() return catalog:addPhoto( item.raw ) end )
			if ok and photo then
				item.photo = photo
				added = added + 1
				log( "ADDED", item.number )
			else
				log( "RESULT", item.number, "ERROR", "Lightroom could not add the photo: " .. tostring( photo ) )
			end
		end
	end, { timeout = 120 } )
	if status ~= "executed" then error( "Lightroom did not let the photos be added: " .. tostring( status ), 0 ) end
	if mustStop() then return "CANCELLED" end

	local photos, numbers = {}, {}
	for _, item in ipairs( job.photos ) do
		if item.photo then
			local problem = ignoredSetting( item.photo, item.settings )
			if problem then
				log( "RESULT", item.number, "ERROR", problem )
			else
				photos[ #photos + 1 ] = item.photo
				numbers[ item.photo:getRawMetadata( "path" ) ] = item.number
			end
		end
	end
	if #photos == 0 then return "END" end

	-- Only a cancelled progress scope stops an export that has begun; leaving the loop does not.
	local progress = LrProgressScope( { title = "Keylapse is exporting" } )
	local ok, message = LrTasks.pcall( function()
		local export = LrExportSession( { photosToExport = photos, exportSettings = exportSettings( job ) } )
		for _, rendition in export:renditions( { progressScope = progress, stopIfCanceled = true } ) do
			local number = numbers[ rendition.photo:getRawMetadata( "path" ) ]
			local made, problem = rendition:waitForRender()
			if made then log( "RESULT", number, "OK" )
			else log( "RESULT", number, "ERROR", "Lightroom could not export the photo: " .. tostring( problem ) ) end
			if mustStop() then progress:cancel() end
		end
	end )
	local cancelled = progress:isCanceled()
	progress:done()
	if not ok then error( message, 0 ) end
	if cancelled then
		if mustStop() then return "CANCELLED" end
		error( "the export was cancelled in Lightroom", 0 )
	end
	return "END"
end

local function work()
	local why = refusal()
	if why then
		append( "status.txt", "REFUSED", why )
		return
	end
	append( "status.txt", "READY", LrApplication.versionString() )
	local number = 1
	while not mustStop() do
		local job = session.folder .. "/job-" .. number .. ".txt"
		if LrFileUtils.exists( job ) then
			local result = "result-" .. number .. ".txt"
			local ok, last = LrTasks.pcall( function()
				return run( readJob( job ), function( ... ) append( result, ... ) end )
			end )
			if ok then append( result, last ) else append( result, "FAILED", last ) end
			number = number + 1
		else
			LrTasks.sleep( 0.3 )
		end
	end
	if LrFileUtils.exists( session.folder ) then append( "status.txt", "STOPPED" ) end
end

function KeylapseExport.start()
	LrTasks.startAsyncTaskWithoutErrorHandler( function()
		session = readSession()
		if session and not abandoned() then work() end
	end, "Keylapse export" )
end
