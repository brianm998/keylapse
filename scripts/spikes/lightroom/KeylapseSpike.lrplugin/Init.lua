-- Says that the plug-in is loaded, then waits for a trigger file in case the lightroom:// link does not work.
require "Spike"
local LrTasks = import "LrTasks"
local LrFileUtils = import "LrFileUtils"

LrTasks.startAsyncTaskWithoutErrorHandler( function()
	local config = KeylapseSpike.config()
	if not config then return end
	KeylapseSpike.ready( config )
	for _ = 1, 1800 do
		if LrFileUtils.exists( config.run .. "/log.txt" ) then return end
		if LrFileUtils.exists( config.run .. "/trigger.txt" ) then
			KeylapseSpike.start( "file" )
			return
		end
		LrTasks.sleep( 1 )
	end
end, "Keylapse spike: wait for a job" )
