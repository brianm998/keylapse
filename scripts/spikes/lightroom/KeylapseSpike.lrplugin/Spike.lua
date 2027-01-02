-- Adds the prepared photos to the throwaway catalog and exports them as 16-bit TIFFs, with no dialog.
-- spike.py writes config.txt beside this file, and jobs.txt in the run folder. Every result goes to
-- <run>/log.txt, one tab-separated line each; the last line is DONE or FAILED.
local LrApplication = import "LrApplication"
local LrDate = import "LrDate"
local LrExportSession = import "LrExportSession"
local LrFileUtils = import "LrFileUtils"
local LrTasks = import "LrTasks"

KeylapseSpike = KeylapseSpike or {}
local S = KeylapseSpike

local function readLines( path )
	local lines = {}
	if not LrFileUtils.exists( path ) then return lines end
	for line in string.gmatch( LrFileUtils.readFile( path ), "[^\r\n]+" ) do lines[ #lines + 1 ] = line end
	return lines
end

local function append( path, ... )
	local parts = {}
	for i = 1, select( "#", ... ) do
		parts[ i ] = string.gsub( tostring( ( select( i, ... ) ) ), "[\t\r\n]", " " )
	end
	local f = assert( io.open( path, "a" ) )
	f:write( table.concat( parts, "\t" ), "\n" )
	f:close()
end

-- config.txt: run folder, catalog file, workspace folder.
function S.config()
	local lines = readLines( _PLUGIN.path .. "/config.txt" )
	if #lines < 3 then return nil end
	return { run = lines[ 1 ], catalog = lines[ 2 ], workspace = lines[ 3 ] }
end

function S.ready( config )
	append( config.run .. "/ready.txt", LrApplication.versionString(), LrApplication.activeCatalog():getPath() )
end

local function inside( path, folder ) return string.sub( path, 1, #folder + 1 ) == folder .. "/" end

-- Never touch a real catalog: the open one must be the expected file and hold only photos from the workspace.
local function checkCatalog( catalog, config )
	if catalog:getPath() ~= config.catalog then
		error( "REFUSED: the open catalog is not the throwaway one" )
	end
	for _, photo in ipairs( catalog:getAllPhotos() ) do
		if not inside( photo:getRawMetadata( "path" ), config.workspace ) then
			error( "REFUSED: the catalog holds photos from outside the test workspace" )
		end
	end
end

local function near( a, b, tolerance )
	return type( a ) == "number" and math.abs( a - b ) <= tolerance
end

-- jobs.txt: raw path, exposure, kelvin, tint.
local function readJobs( config )
	local jobs = {}
	for _, line in ipairs( readLines( config.run .. "/jobs.txt" ) ) do
		local raw, ev, kelvin, tint = string.match( line, "^([^\t]+)\t([^\t]+)\t([^\t]+)\t([^\t]+)$" )
		if not raw then error( "Bad line in jobs.txt" ) end
		jobs[ #jobs + 1 ] = { raw = raw, ev = tonumber( ev ), kelvin = tonumber( kelvin ), tint = tonumber( tint ) }
	end
	if #jobs == 0 then error( "jobs.txt is empty" ) end
	return jobs
end

local function settingsMatch( job )
	local d = job.photo:getDevelopSettings()
	local ev = d.Exposure2012 or d.Exposure
	return near( ev, job.ev, 0.011 ) and near( d.Temperature, job.kelvin, 1 ) and near( d.Tint, job.tint, 1 ),
		ev, d.Temperature, d.Tint
end

local function run( config, trigger, log )
	local catalog = LrApplication.activeCatalog()
	log( "START", trigger, LrDate.currentTime() )
	checkCatalog( catalog, config )
	local jobs = readJobs( config )

	log( "TIME", "add", LrDate.currentTime() )
	local status = catalog:withWriteAccessDo( "Keylapse spike: add photos", function()
		for _, job in ipairs( jobs ) do job.photo = catalog:addPhoto( job.raw ) end
	end, { timeout = 120 } )
	if status ~= "executed" then error( "Adding photos: " .. tostring( status ) ) end

	-- Question: does addPhoto read the sidecar? If not, set the values through the SDK and say so.
	log( "TIME", "settings", LrDate.currentTime() )
	local missing = {}
	for i, job in ipairs( jobs ) do
		local ok, ev, kelvin, tint = settingsMatch( job )
		log( "SIDECAR", i, ok and "applied" or "ignored", ev, kelvin, tint )
		if not ok then missing[ #missing + 1 ] = job end
	end
	if #missing > 0 then
		catalog:withWriteAccessDo( "Keylapse spike: settings", function()
			for _, job in ipairs( missing ) do
				local preset = LrApplication.addDevelopPresetForPlugin( _PLUGIN, "spike " .. job.ev .. " " .. job.kelvin, {
					Exposure2012 = job.ev, WhiteBalance = "Custom", Temperature = job.kelvin, Tint = job.tint,
				} )
				job.photo:applyDevelopPreset( preset, _PLUGIN )
			end
		end, { timeout = 120 } )
		for i, job in ipairs( jobs ) do
			local ok, ev, kelvin, tint = settingsMatch( job )
			log( "PRESET", i, ok and "applied" or "ignored", ev, kelvin, tint )
		end
	end

	local photos = {}
	for i, job in ipairs( jobs ) do photos[ i ] = job.photo end
	local session = LrExportSession( {
		photosToExport = photos,
		exportSettings = {
			LR_exportServiceProvider = "com.adobe.ag.export.file",
			LR_export_destinationType = "specificFolder",
			LR_export_destinationPathPrefix = config.run .. "/lightroom-out",
			LR_export_useSubfolder = false,
			LR_collisionHandling = "overwrite", -- "ask" would open a dialog; the folder is new and empty
			LR_reimportExportedPhoto = false,
			LR_renamingTokensOn = false,
			LR_extensionCase = "lowercase",
			LR_format = "TIFF",
			LR_export_bitDepth = 16,
			LR_export_colorSpace = "sRGB",
			LR_tiff_compressionMethod = "compressionMethod_None",
			LR_tiff_preserveTransparency = false,
			LR_size_doConstrain = false,
			LR_outputSharpeningOn = false,
			LR_useWatermark = false,
			LR_includeVideoFiles = false,
			LR_embeddedMetadataOption = "all",
		},
	} )
	log( "TIME", "export", LrDate.currentTime() )
	-- Blocks until every file is written. spike.py counts and opens the files; nothing here is taken as proof.
	session:doExportOnCurrentTask()
	log( "TIME", "end", LrDate.currentTime() )
	log( "DONE", #jobs )
end

function S.start( trigger )
	if S.running then return end
	S.running = true
	LrTasks.startAsyncTaskWithoutErrorHandler( function()
		local config = S.config()
		if config and not LrFileUtils.exists( config.run .. "/log.txt" ) then
			local function log( ... ) append( config.run .. "/log.txt", ... ) end
			local ok, message = LrTasks.pcall( run, config, trigger, log )
			if not ok then log( "FAILED", message ) end
		end
		S.running = false
	end, "Keylapse spike: export" )
end
