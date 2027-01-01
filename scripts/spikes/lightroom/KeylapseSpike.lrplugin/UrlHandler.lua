-- The address carries no data: any web page can open a lightroom:// link, so it may only start the
-- job that spike.py already prepared.
require "Spike"
return { URLHandler = function( _ ) KeylapseSpike.start( "url" ) end }
